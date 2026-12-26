# Architektura

## C4 — Kontext systému

```mermaid
graph LR
  app[retail app<br/>KMP, ADR-0064]
  kc[(Keycloak<br/>realmy customers + operator)]

  edge[(customer-edge)]:::svc

  party[party-service]
  acc[account-service]
  bal[balance-service]
  tx[transaction-service]
  stmt[statement-service]
  dom[domestic-payment]
  sepa[sepa-payment]
  sca[sca-service]
  notif[notification-service]

  app -- "HTTPS + zákaznický JWT" --> edge
  edge -. "validace JWT (customers realm)" .-> kc
  edge -. "získání M2M tokenu (operator realm)" .-> kc

  edge -- "M2M token + X-Customer-Party-Id" --> party
  edge --> acc
  edge --> bal
  edge --> tx
  edge --> stmt
  edge --> dom
  edge --> sepa
  edge --> sca
  edge --> notif

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Kontejner (vnitřní struktura)

```mermaid
graph TB
  subgraph "openbank-customer-edge (Quarkus 3.x, bezstavová)"
    direction TB
    rest1["REST<br/>CustomerEdgeResource<br/>class @RolesAllowed ROLE_CUSTOMER"]
    rest2["REST<br/>OnboardingResource<br/>@PermitAll /onboarding/start"]
    idsvc[Doména<br/>CustomerIdentity<br/>party-id z JWT]
    client[Adaptér<br/>UpstreamClient<br/>singleton JDK HttpClient]
    tok[Cache M2M tokenu<br/>client_credentials, 60s buffer]
  end

  rest1 --> idsvc
  rest1 --> client
  rest2 --> client
  client --> tok

  client -.-> up[(upstream služby)]
  tok -.-> kc[(Keycloak operator realm)]
```

## Hexagonální vrstvy

Rozložení balíčků odráží **ports-and-adapters**, doména je ale záměrně tenká — jde o bránu, ne vlastníka agregátu:

```
com.openbank.customeredge/
├── domain/
│   └── model/                  CustomerIdentity (autentizovaný principal party)
│
└── infrastructure/
    └── rest/                   CustomerEdgeResource  (autentizovaná allow-list proxy)
                                OnboardingResource    (anonymní start cesta)
                                UpstreamClient        (odchozí HTTP + M2M token)
```

**Pravidlo závislostí:** doménový model nemá žádné frameworkové importy; REST resources a upstream klient jsou infrastrukturní adaptéry. Není zde vrstva `application/usecase` ani perzistenční adaptér — edge nedrží stav.

## Proč dvě resource třídy

`CustomerEdgeResource` nese **třídní** `@RolesAllowed("ROLE_CUSTOMER")`. V Quarkusu tato třídní anotace předbíhá metodový `@PermitAll`: OIDC 401 challenge se vyvolá dřív, než se vyhodnotí metodová anotace, **i při lazy autentizaci** (`quarkus.http.auth.proactive=false`). Umístit neautentizovaný `POST /onboarding/start` do vlastní neanotované třídy (`OnboardingResource`) je jediný spolehlivý způsob, jak ho udělat skutečně veřejným, aby se aplikace mohla zaregistrovat ještě před Keycloak session.

## Příchozí vs. odchozí auth (výměna tokenu)

```mermaid
sequenceDiagram
  participant App as retail app
  participant Edge as customer-edge
  participant KC as Keycloak
  participant Up as upstream služba

  App->>Edge: GET /customer/v1/accounts<br/>Authorization: Bearer <zákaznický JWT>
  Edge->>Edge: Quarkus OIDC validuje JWT<br/>(customers realm, pinned issuer)
  Edge->>Edge: customer() → partyId z party_id / sub
  alt M2M token v cache a čerstvý
    Edge->>Edge: použij cached servisní token
  else expirovaný (<60s zbývá)
    Edge->>KC: POST token (client_credentials, operator realm)
    KC-->>Edge: access_token (+expires_in)
  end
  Edge->>Up: GET .../accounts?partyId=…<br/>Authorization: Bearer <M2M token><br/>X-Customer-Party-Id: <partyId>
  Up-->>Edge: 200 (nebo 4xx/5xx)
  Edge-->>App: proxovaná odpověď (502 při selhání transportu)
```

Zákaznický token (z customers realmu) se **nikdy nepřeposílá** — upstreamy validují vůči operátorskému realmu `openbank`. Edge razí vlastní M2M token a identitu volajícího předává jen hlavičkou `X-Customer-Party-Id` (oprava „B4" v `UpstreamClient`).

## UpstreamClient — poznámky k návrhu

- **Singleton `HttpClient`** po celou dobu života aplikace — jeden sdílený connection pool, žádný únik vlákna/fd na request.
- **Vynucené HTTP/1.1** — výchozí JDK (HTTP/2 přes cleartext h2c) rozbíjí POST-s-tělem během upgrade handshake vůči in-cluster serverům, projevuje se to jako falešné 502.
- **Explicitní timeouty** — connect timeout na builderu (`connect-timeout-ms`, default 5000), per-request timeout (`request-timeout-ms`, default 10000).
- **Deadline sjednocené schránky notifikací** — sloučený feed stran sdílí jeden agregovaný deadline 10 s; každé upstream čtení dostane jen zbývající čas, takže sekvenční syntetická čtení zkracují svůj timeout místo spouštění nových vln. Deadline čte injektovaný monotónní ticker (v produkci `System::nanoTime`), takže jej testy řídí ve virtuálním čase. Striktní načtení inventáře zastoupení sdílí deadline volajícího pro upstream čtení i zpracování profilů. Vypršelý rozpočet odmítne ještě před odesláním požadavku; nedostupný inventář odmítne celou schránku místo vrácení pouze osobního profilu. Interní testovací overload také přijímá monotónní ticker, veřejné overloady nadále používají `System::nanoTime`.
- **`@ConfigProperty` injekce do field (ne konstruktor)** — defaultní hodnoty Kotlin konstruktoru zastiňují Arc injekci, což tiše nechalo client secret `""` → každý fetch tokenu 401. Field injekce běží po konstrukci a aplikuje konfiguraci spolehlivě.
- **Cache M2M tokenu** — `client_credentials` token cachován do 60 s před expirací; refresh je `@Synchronized`.
- **Varianty operací** — `get` (JSON), `getRaw` (zachová upstream Content-Type pro camt.053 XML / MT940 / PDF, čte se jako `ByteArray`, aby nedošlo k poškození kódováním), `post` (idempotency-aware), `postAnonymous` (onboarding, bez party hlavičky).
- **Režim selhání** — jakákoli výjimka transportu degraduje na JSON `502 {"error":"upstream unavailable"}`.
- **Syntetická značka (ADR-0252)** — každý upstream request staví `upstreamRequest()`, který přidá `x-openbank-synthetic: true`, když vstupní filtr edge request přijal jako syntetický (MDC nebo OTel baggage, obojí nastavené jen pro principála z `openbank.synthetic.trusted-principals`). Hlavičku od klienta nikdy nekopíruje. Jedinou výjimkou je request na token. `UpstreamClientSyntheticTaintTest` hlídá chování i jediný vstupní bod.

## Deadline sjednocené notifikační schránky

Sjednocená notifikační schránka (`UnifiedNotificationInbox`) používá jeden monotónní souhrnný deadline 10 sekund (`UNIFIED_NOTIFICATION_TIMEOUT_SECONDS`) pro všechny party feedy. Syntetické požadavky zůstávají sekvenční na vlákně volajícího, aby zachovaly taint; každý upstream request dostane jen zbývající rozpočet deadline. Běžné požadavky čtou party feedy souběžně (nejvýše 16 současně na repliku, 128 ve frontě) pod stejným deadline. Po vypršení se další party už nevolají a schránka selže uzavřeně odpovědí `502 {"code":"NOTIFICATIONS_UNAVAILABLE"}` bez částečných výsledků.

## Model vlastnictví / IDOR

Některé upstreamy omezují jen podle `accountId` (party hlavička je tam jen poradní), takže edge je hranicí IDOR:

- `getAccount`, `getBalance`, `listTransactions`, `listStatements`, `renderStatement`, iniciace plateb — edge dohledá účet z account-service a ověří `account.partyId == party z JWT` (`ownsAccount`) před proxováním; nevlastněné/neexistující id vrací **403** (záměrně ne 404, aby se předešlo existenčnímu oraclu).
- `getProfile`, `listNotifications`, `listDevices` — implicitně omezeno na party (upstream dotaz používá party z JWT, nikdy klientské id).
- `enrollDevice` — path param `partyId` se musí rovnat party z JWT.
- `registerDevice`, `initiateChallenge`, `openAccount` — `partyId` se injektuje z JWT (přes Jackson, přepíše jakoukoli klientskou hodnotu), takže volající jej nemůže dodat.
- `CustomerHoldingsResource` (`/holdings/{holdingId}`) — wealth-service pracuje jen s id aktiva, takže edge aktivum načte a před každým čtením, přeceněním nebo stažením ověří `ownerPartyId == party volajícího`. Nevlastněné, neznámé i chybně zapsané id vrací shodně **404**, takže odpověď nic neprozradí; upstream dostane jen kanonické UUID. Zdroj ocenění nastavuje edge (`CUSTOMER_DECLARED`), nikdy ho nečte z těla.
- Debtor id platby se parsuje Jacksonem (last-wins, shodně s upstreamem), aby se zavřel obejití IDOR přes dvojitý klíč; `cursor` je URL-enkódovaný, aby nemohl injektovat další query parametry.

### Sloučená party

`PartyMergeResolver` se party-service ptá, zda byla party z tokenu sloučena, a na všech cestách pak používá přeživší party. Každá replika si sloučení drží hodinu, odpověď „nesloučeno“ pět minut a neúspěšné čtení třicet sekund. Když party-service neodpovídá, sloučení zjištěné dřívějším čtením platí dál; bez něj se použije party z tokenu. Selžou-li dvě čtení po sobě, platí to, které došlo v řetězu sloučení dál. Souběžné požadavky jedné party sdílejí jeden dotaz a každé čtení se vzdá po dvou sekundách.

### Uzavřená party

`ClosedPartyFilter` běží na každé cestě a volajícího, jehož party je `CLOSED`, odmítne s 403 `SERVICE_NOT_AVAILABLE`. Registrace passkey, přihlášení a obnovení relace zákaznický token nenesou, proto se `ClosedPartyGuard` ptají samy, než relaci vydají. Možné zůstává jen ukončení relace. Nejdřív se následuje sloučení, i z duplicity uzavřené až po sloučení, takže rozhoduje přeživší party. Za uzavřenou firmu nelze jednat přes `X-Acting-For`. Každý jiný stav než `CLOSED` projde, stejně jako volající bez záznamu party.

Dotaz se vzdá po jedné sekundě. Když selže, požadavek pokračuje a roste `openbank_edge_closed_party_lookup_failed_total`; po deseti minutách se spustí `CustomerEdgeClosedPartyLookupFailing`. `CLOSED` se drží v cache natrvalo, jiný stav pět minut na repliku.

**Známé omezení:** `getChallenge` není na edge kontrolován na vlastnictví (neprůhledné id challenge, žádná citlivá data kromě status/method/expires) — sledováno v threat modelu. Plné vynucení přes OPA sidecar je follow-up fleet sweepu ADR-0034 (ADR-0065 §3).

## Principy

1. **Deny-by-default allow-list** — existují jen cesty v této službě; cokoli jiného je 404.
2. **Oddělení realmů** — validuje se příchozí token customers realmu; razí se odchozí M2M token operátorského realmu; nikdy ne tentýž token.
3. **Edge je hranicí IDOR** — vlastnictví se vynucuje zde vždy, když upstream omezuje jen podle id.
4. **Bezstavová** — bez DB, bez outboxu, bez doménového stavu; horizontálně škálovatelná, levně škáluje na nulu.
5. **Obohacuj na edge** — drž bankovní detail (rozdělení IBAN/BBAN, právní jméno, defaulty plateb) mimo mobilního klienta.

## Delegované akce nad kartou se ptají na capability té akce (ADR-0375 D7)

Ke sdílené kartě se chodí přes `mayControlCard(id, party, capability)`: držitel a majitel účtu
projdou rovnou, kdokoli jiný potřebuje ACTIVE delegaci nesoucí capability **té konkrétní akce**.
Na kterou capability se která akce ptá, je celá ta kontrola — a dřív to byla pro všechno stejná:

| akce | capability, na kterou se ptá |
|---|---|
| výpis sdílené karty, čtení detailu | `CARD_VIEW` |
| `PUT /cards/{id}/limits` | `CARD_MANAGE_LIMITS` |
| `POST /cards/{id}/freeze`, `/unfreeze`, `/block` | `CARD_MANAGE_STATUS` |
| `PUT /cards/{id}/controls` (contactless, online, ATM, zahraničí) | `CARD_MANAGE_CHANNELS` |

Před ADR-0375 D7 se poslední dva řádky ptaly taky na `CARD_MANAGE_LIMITS`, takže dvě capabilities,
které slovník grantů nabízí, byly grantovatelné a nikým nečtené — a delegát s pouhými limity mohl
kartu zmrazit a vypnout jí kanály. Obě karetní presety udělují všech pět karetních capabilities,
takže delegáta z presetu se to nedotkne; mění se případ ručně složeného grantu jen s limity.

Routa s transakcemi karty tu neexistuje, a proto `CARD_VIEW_TRANSACTIONS` pořád nemá enforcera —
nemá co hlídat, spíš než že by hlídalo špatně.

### Čtení účtu se řídí stejným pravidlem (ADR-0375 D7)

| čtení | capability, na kterou se ptá |
|---|---|
| `GET /accounts/{id}` — záznam účtu | `ACCOUNT_VIEW_DETAILS` |
| `GET /balances/{id}` | `ACCOUNT_READ_BALANCES` |
| `GET /accounts/{id}/transactions` | `ACCOUNT_READ_TRANSACTIONS` |
| `GET /statements/{id}` a render jednoho výpisu | `ACCOUNT_DOWNLOAD_STATEMENTS` |

Detail se do 12. 11. 2026 ptal na `ACCOUNT_READ_BALANCES`, takže záznam účtu byl dosažitelný
autoritou pro zůstatky. Obě routy s výpisy se ptaly jen na vlastnictví, takže delegát, který
capability pro výpisy dostal, byl pokaždé odmítnut; teď sdílí jeden helper `mayReadStatements`,
protože výpis seznamu i render jsou tatáž autorita a dvě kopie téhož testu jsou dvě věci, co se
rozejdou.

Pozor na asymetrii oproti opravě u karet: **tahle není zadarmo.** Presety „Účetní" a „Pokladník"
udělují `ACCOUNT_READ_BALANCES` bez `ACCOUNT_VIEW_DETAILS` — a právě proto se do záznamu dostaly.
Katalog presetů opravuje dopředná migrace; už vystavené granty si nesou, co dostaly, a o detail
přijdou, dokud je poskytovatel nesdílí znovu.
