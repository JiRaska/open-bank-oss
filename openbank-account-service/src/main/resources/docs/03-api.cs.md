# API & contracts

## Base path

- **Production base:** `http://openbank-account-service:8100/api/v1` (in-cluster)
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8100/q/openapi)
- **Swagger UI (dev):** [`/q/swagger-ui`](http://localhost:8100/q/swagger-ui)

## Autentizace

Všechny endpointy vyžadují **Keycloak Bearer token** s realm `openbank`. Mutační operace navíc role-gated:

V produkci používají trasy `/api/*` autentizaci bearer tokenem na obou portech. Běžný HTTP
port je 8100. TLS port 8443 navíc vyžaduje důvěryhodný klientský certifikát pro navázání
spojení, samotný certifikát však volajícího API neautentizuje: požadavek bez bearer tokenu
vrací 401. Na obou portech platí stejné kontroly rolí u jednotlivých tras. Rozhodnutí OPA se
vynucují pouze při `AUTHZ_ENFORCE=true`.

| Role | Práva |
|---|---|
| `ROLE_VIEWER` | GET only |
| `ROLE_OPERATOR` | GET + open / freeze / unfreeze / close |
| `ROLE_COMPLIANCE` | GET + freeze / unfreeze (court orders) |
| `ROLE_ADMIN` | vše |

## Idempotence

Všechny **POST / PUT / PATCH** vyžadují header:

```
Idempotency-Key: <client-generated-uuid-v4>
```

Pravidla:
- Klient generuje UUID v4 per logical request (NE per HTTP retry).
- Key+endpoint cache 24h v Redis. Stejný key + stejný body → vrátí cached response (replay-safe).
- Stejný key + jiný body → **409 Conflict** s `code=idempotency-key-mismatch`.

## Klíčové endpointy

### Open account

```http
POST /api/v1/accounts
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b

{
  "ownerPartyId": "party-abc123",
  "type": "CURRENT",
  "currency": "EUR",
  "initialBalance": { "amount": "1000.00", "currency": "EUR" }
}
```

```http
201 Created
Location: /api/v1/accounts/acc-7f3e2a1b
Content-Type: application/json

{
  "id": "acc-7f3e2a1b",
  "iban": "CZ6508000000192000145399",
  "ownerPartyId": "party-abc123",
  "type": "CURRENT",
  "currency": "EUR",
  "status": "ACTIVE",
  "openedAt": "2026-05-29T10:42:13Z"
}
```

**Side-effects:**
- `account_outbox` row s eventem `AccountOpened` (dispatcher publikuje do Kafka < 1s).
- `audit-service` zaeviduje (consumer eventu).

### Freeze account

```http
POST /api/v1/accounts/{id}/freeze
Idempotency-Key: ...

{
  "reason": "AML_HOLD",
  "reference": "case-2026-1234",
  "expiresAt": "2026-06-15T00:00:00Z"
}
```

Reasons: `AML_HOLD`, `COURT_ORDER`, `FRAUD_INVESTIGATION`, `CUSTOMER_REQUEST`.

### Způsobilost účtu (standing)

Každá odpověď, která vrací účet, nese `standing`: odpověď na otázku, zda z účtu smí peníze odejít
nebo na něj přijít (ADR-0374 D4). Platební služby čtou tuto hodnotu spolu s účtem a nevykládají si
samy `status`.

```json
"standing": { "mayDebit": false, "mayCredit": false, "reason": "ACCOUNT_FROZEN" }
```

| `status` | `mayDebit` | `mayCredit` | `reason` |
|---|---|---|---|
| `ACTIVE` | true | true | null |
| `DORMANT` | false | true | `ACCOUNT_DORMANT` |
| `PENDING_ACTIVATION` | false | false | `ACCOUNT_PENDING_ACTIVATION` |
| `FROZEN` | false | false | `ACCOUNT_FROZEN` |
| `CLOSED` | false | false | `ACCOUNT_CLOSED` |

**Stav klienta.** Když party-service ohlásí klienta jako `SUSPENDED` nebo `CLOSED`, zmrazí se
všechny jeho účty ve stavu `ACTIVE`. Jakmile je klient znovu `ACTIVE`, tato zmrazení se zruší.
Zmrazení zadané přes `POST .../freeze` událost klienta nikdy nezruší a zmrazí-li operátor účet
zmrazený kvůli klientovi, přebírá zmrazení operátor. `reason` je v obou případech
`ACCOUNT_FROZEN`. Při zmrazení kvůli stavu klienta se zákazníkovi neposílá žádné oznámení.

**Oznámení zákazníkovi.** Zmrazení přes `POST .../freeze` vyžádá oznámení `ACCOUNT_FROZEN` pouze
s číslem účtu. Zaznamenaný důvod zůstává v události `AccountStatusChanged` pro personál a audit.

### Authorizations

```http
POST /api/v1/accounts/{id}/authorizations
{
  "partyId": "party-xyz",
  "role": "SIGNATORY",
  "scope": ["VIEW", "TRANSACT"]
}
```

## Error model

Sjednocený přes `openbank-libs.api.ApiError`:

```json
{
  "type": "https://openbank.example/errors/account-frozen",
  "title": "Account is frozen",
  "status": 422,
  "detail": "Account acc-7f3e2a1b is frozen (reason=AML_HOLD until 2026-06-15)",
  "instance": "/api/v1/accounts/acc-7f3e2a1b/close",
  "correlationId": "01HXXXX...",
  "code": "account-frozen"
}
```

| HTTP | code | Kdy |
|---|---|---|
| 400 | `validation-failed` | DTO validace (Iban, Currency, …) |
| 401 | `unauthorized` | chybí / neplatný token |
| 403 | `forbidden` | role chybí pro endpoint |
| 404 | `account-not-found` | ID neexistuje |
| 404 | `PROTECTION_ACCOUNT_NOT_FOUND` | stav chráněného účtu pro neznámý účet |
| 404 | `PROTECTION_PARTY_NOT_FOUND` | stav chráněného účtu pro neznámou stranu |
| 409 | `idempotency-key-mismatch` | replay s jiným body |
| 409 | `account-already-closed` | close již proběhl |
| 422 | `account-frozen` | mutace na frozen účtu |
| 422 | `insufficient-authorization` | not OWNER pro tuto operaci |
| 422 | `PRODUCT_REVISION_NOT_PUBLISHED` | otevření produktu bez publikované revize k pinu (ADR-0341 D1) |
| 503 | `PRODUCT_CATALOG_UNAVAILABLE` | katalog při otevření nedostupný; nic se neuloží, opakovat po `Retry-After` |
| 429 | `rate-limited` | per-token quota |
| 500 | `internal-error` | nečekaná chyba (s correlationId pro support) |

## Eventy

Topic: `openbank.account.events.v1` (CloudEvents binding, JSON).

| Event type | Trigger | Payload (klíčové fieldy) |
|---|---|---|
| `account.opened.v1` | POST /accounts | id, iban, ownerPartyId, type, currency, openedAt |
| `account.frozen.v1` | POST .../freeze | id, reason, reference, frozenAt, expiresAt |
| `account.unfrozen.v1` | POST .../unfreeze | id, reason, unfrozenAt |
| `account.closed.v1` | POST .../close | id, reason, closedAt, finalBalance |
| `authorization.granted.v1` | POST .../authorizations | accountId, partyId, role, scope |
| `authorization.revoked.v1` | DELETE .../authorizations/{id} | accountId, partyId, revokedAt |

Eventy jsou **append-only**; opravy se dělají kompenzačním eventem (např. `account.unfrozen.v1`), ne přepisem.

## Backward compatibility

- **API verze v URL** (`/api/v1/...`). Breaking změny = `/api/v2/...`, v1 běží paralelně 6 měsíců.
- **Event verze v topic name** (`...v1`). Schema evolution: jen additive (přidání optional fieldů), breaking = nový topic.
- **OpenAPI diff** v CI proti `main` — fail pokud removed endpoint / required-added field bez verze bumpu.

## Autentizace listenerů

Pod `/api/*` je na obou listenerech přijímán jen mechanismus bearer a oprávnění nově vyžaduje autentizovaného volajícího místo toho, aby povolovalo všechny. Důvěryhodný klientský certifikát na mTLS listeneru je pouze transportní autentizace. Trasa bez vlastní bezpečnostní anotace je proto bez bearer tokenu odmítnuta. Veřejné trasy s metadaty `GET /api/v1/info` a `GET /api/v1/config` jsou výslovně povoleny bez něj.

**Zákaznický rozsah (#17843).** Čtení účtu a změny kapes, cílů, přezdívky a zrušení, které přeposílá
customer-edge, nesou `X-Customer-Party-Id`; účet musí patřit této straně, jinak odpověď 404. Zda jde o
volání za zákazníka, rozhoduje ověřený volající (libs `CustomerContext`), ne přítomnost hlavičky:
servisní účet customer-edge bez hlavičky dostane stejné 404. Personál a stroje bez hlavičky mají dosah,
který určuje jejich OPA oprávnění. Čtení `/authorizations/effective` odpovídá 404 stejně, i pro účet bez
záznamu vlastníka.

## Stav chráněného účtu (API 1.40.0)

Dvě čtení hlásí, zda je zřízen chráněný účet (o.s.ř. §304c):

| Čtení | Kdo je smí volat |
|---|---|
| `GET /api/v1/accounts/{accountId}/protection` | Přihlášený personál s některou z rolí operátor, supervizor, compliance, auditor nebo s jednou ze čtyř právních rolí. Žádný stroj. |
| `GET /api/v1/parties/{partyId}/protection` | Stejný personál a dva stroje: vlastní klient customer-edge pro zákaznický kanál a vlastní klient party-service před sloučením strany. |

Všichni ostatní dostanou 403, včetně administrátora, role viewer, každého jiného stroje i člověka,
který má jen `ROLE_API`. K žádné jiné operaci chráněného účtu nemá přístup ani jeden z těchto strojů. To, že se
zákazník ptá na vlastní stranu, ověřuje customer-edge; account-service tuto kontrolu neopakuje.

Čtení podle strany hlásí zřízenou žádost, pokud existuje, jinak nejnovější žádost, která stále
probíhá, jinak žádnou žádost. Žádost vzatá zpět se nehlásí.

| Pole | Význam |
|---|---|
| `protected` | `true` jen tehdy, když je hlášená žádost ve stavu `ESTABLISHED`. |
| `requestId`, `status` | Hlášená žádost; obě pole jsou null, když žádná není. |
| `designatedAccountId`, `designatedAt` | Chráněný účet a datum jeho zřízení; do té doby null. |
| `protectedAmount`, `remaining` | Zatím se nemodelují, vždy null. |
| `withdrawalPending` | Jen u čtení podle strany. `true`, když bylo zaznamenáno zpětvzetí hlášené žádosti a čeká na potvrzení druhou identitou. Neříká, kdo je zaznamenal ani proč. |
| `requestInProgress` | Jen u čtení podle strany. `true`, když aspoň jedna žádost strany není ve stavu `ESTABLISHED` ani `WITHDRAWN`, a to i tehdy, když je hlášená žádost zřízená. Chybějící pole znamená, že to není známo. |

Neznámý účet odpoví 404 s kódem `PROTECTION_ACCOUNT_NOT_FOUND`. Strana, která zde nemá účet ani
žádost o chráněný účet, odpoví 404 s kódem `PROTECTION_PARTY_NOT_FOUND`. Jakákoli jiná odpověď mimo
2xx, včetně 404 bez těchto kódů, znamená, že stav není znám. Volající ji nesmí vydávat za ochranu ani
za její neexistenci.

Při sloučení stran account-service žádost nepřesouvá. Party-service proto sloučení strany odmítne,
dokud je `requestInProgress` `true` nebo se nedá přečíst. Jak dohledat žádosti, které takto uvázly
dříve, popisuje runbook `docs/runbooks/protected-account-rollout-rollback.md`.

## Rezervace platebních limitů

Každý požadavek vyžaduje v hlavičce `Idempotency-Key` kanonické UUID platby. Pokud klíč chybí nebo nesouhlasí s ID platby, služba vrátí 400 ještě před zápisem.

Tyto operace smí volat jen služby domácích plateb, SEPA plateb a okamžitých SEPA plateb. I v režimu,
kdy se rozhodnutí autorizační politiky jen zaznamenává, služba ověří subjekt tokenu, identitu klienta
a uživatelské jméno jeho služebního účtu. Ostatním volajícím vrátí 403. Rezervaci může potvrdit
nebo uvolnit jen služba, která ji vytvořila.

| Operace | Kdy ji platební služba volá |
|---|---|
| `POST /api/v1/accounts/{accountId}/payment-limit-reservations` | Před odesláním platby. |
| `POST .../{paymentId}/confirm` | Platba byla přijata. |
| `POST .../{paymentId}/release` | Platba prokazatelně neproběhla. |

Platební služba, která nedostane odpověď, nesmí platbu odeslat. Když je výsledek odeslané platby
nejasný, rezervace zůstává otevřená.

Nasazení account-service předává částky v korunách a eurech v proměnné
`OPENBANK_ACCOUNT_PAYMENT_LIMITS_DEFAULTS`. Pro osobní i firemní účty platí stejné částky.

| Měna účtu | Na jednu platbu | Na účet za kalendářní den |
|---|---:|---:|
| CZK | 100 000,00 | 200 000,00 |
| EUR | 4 000,00 | 8 000,00 |

Platba přesně na hranici projde. O haléř nebo cent víc už služba odmítne. Otevřené rezervace a potvrzené
platby se sčítají přes všechny tři platební služby. Den začíná o půlnoci pražského času. Uvolnění vrátí
částku do limitu původního dne rezervace. Měny se nepřepočítávají.

Nastavení `openbank.account.payment-limits.defaults` obsahuje položky `MĚNA:naPlatbu:naDen`
oddělené čárkami. Služba při spuštění porovná požadované částky s tabulkou
`payment-limits/ceilings-v1.txt`. Provozní nastavení smí oba limity snížit. Neschválená měna nebo
překročení kteréhokoli stropu zabrání spuštění. Změna bankovních stropů vyžaduje samostatnou
revizi a schválení druhou osobou (ADR-0374 D5).

Pro měnu vynechanou v nastavení vrací rezervace 503. Částky se z tabulky automaticky nedoplní.
Bez nastavení nelze vytvářet rezervace. Každou platební službu je nutné aktivovat samostatně.

Limity jsou zatím jedna hodnota na měnu pro celou banku. ADR-0374 počítá s tím, že se budou brát
z katalogu produktů podle produktu.

## Nezávislé schválení operátorem

Pro operace freeze, unfreeze, close použijte `/api/v1/accounts/{id}/lifecycle-proposals/{operation}`.
Oba pracovníci potřebují oprávnění k dané operaci, ověřenou identitu osoby a ověření přístupovým klíčem
z posledních pěti minut. GET `/state` vrátí výchozí stav, cílový stav a revizi. Přes POST odešlete
revizi a stručné zdůvodnění bez osobních údajů. Návrh potvrzuje odpověď 202 se stavem `PENDING`.
Vyprší za patnáct minut. Jiná osoba s jiným účtem přečte `/{approvalId}/review` a přes PATCH
`/{approvalId}` odešle přesný otisk a výslovný souhlas nebo zamítnutí. Zamítnutí ponechá původní stav.
Schválení vyžaduje novou kontrolu stavu a kontrolu revize při zápisu do databáze. Obecná schvalovací
fronta tyto příkazy nespouští.

Služba rezervuje jednorázové provedení před zápisem do databáze. Provedení potvrzuje až úspěšná
odpověď PATCH se stavem `EXECUTED`. Při nejistém výsledku ověřte před novým návrhem audit a aktuální
stav záznamu. Hlasování nikdy automaticky neopakujte.

Účet mohou uzavřít jen správci. Odblokování vyžaduje blokaci operátorem. Odblokování i uzavření vyžadují aktuální ověření právního stavu bez aktivních omezení.

### Opakování návrhu

Každý návrh přes POST vyžaduje hlavičku `Idempotency-Key` (1 až 128 znaků, písmena A–Z a a–z,
číslice, tečka, podtržítko, dvojtečka a spojovník). Konzole používá UUID žádosti ze schvalovacího
lístku. Opakování v průběhu 24 hodin vrátí původní odpověď 202 při shodě operace, cíle, důvodu
a revize. Změna údajů nebo nedokončené odeslání vrátí 409. Při nejasném výsledku ověřte stav ve
frontě a zachovejte stejný klíč. Potvrzení o přijetí návrhu dokládá pouze jeho zařazení do fronty.
