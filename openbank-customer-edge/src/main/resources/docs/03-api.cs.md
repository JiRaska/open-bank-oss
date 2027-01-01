# API & kontrakty

## Báze cesty

- **Veřejná báze:** `https://customer.open-bank.tech/customer/v1` (sandbox)
- **In-cluster app port:** 8128
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8128/q/openapi) — zdroj: `src/main/resources/openapi.yaml` (`info.version: 1.88.0`)

Kontrakt **je** formalizován v `openapi.yaml`. URL prefix je `/customer/v1` (pozn.: jde o vlastní zákaznickou verzní osu edge, odlišnou od `/api/v1` jednotlivých upstreamů).

## Autentizace

### Příchozí (volající → edge)

**Keycloak Bearer token** z realmu `openbank-customers`. Issuer je připnutý na veřejnou URL realmu (`QUARKUS_OIDC_TOKEN_ISSUER`, default `https://kc.open-bank.tech/realms/openbank-customers`); role se čtou z `realm_access/roles`.

| Cesta | Auth |
|---|---|
| `POST /onboarding/start` | **anonymní** (`@PermitAll`, v `OnboardingResource`) |
| `GET /app/version-policy`, `GET /app-copy` | **anonymní** (`@PermitAll`, vlastní třídy) |
| vše ostatní | vyžadována `ROLE_CUSTOMER` (`@RolesAllowed`, třídní na `CustomerEdgeResource`) |

Lazy autentizace (`quarkus.http.auth.proactive=false`) drží veřejnou cestu skutečně anonymní, zatímco všechny ostatní cesty stále 401 bez platného zákaznického tokenu.

## Důvody odmítnutí

Odpověď o platbě ukazuje důvod odmítnutí jen tehdy, když s ním zákazník může něco udělat: `INSUFFICIENT_FUNDS`, `INVALID_ACCOUNT_NUMBER`, `INVALID_BANK_CODE`, `BENEFICIARY_ACCOUNT_CLOSED`, `INVALID_IBAN`, `INVALID_BIC`, `AMOUNT_LIMIT_EXCEEDED` nebo `TECHNICAL_ERROR`. Každý jiný důvod, i ten, který platební služba přidá později, se čte jako `DECLINED`. Podrobnosti a provozní pole platební služby (`submittedAt`, `updatedAt`, `aggregateRevision` a podobná) se vynechávají. Platí to pro všechny platební služby včetně tuzemských plateb. Odmítnutý požadavek (4xx) si ponechává podrobnosti validace jednotlivých polí; chybový text, který jmenuje neuvedený důvod nebo kontrolu, zní `The request was not accepted`.

## Idempotence

Edge idempotenční klíče **neukládá**. U cest, jejichž upstream klíč vyžaduje, se hlavička `Idempotency-Key` od volajícího přeposílá:

- **`POST /domestic-payments`, `POST /sepa-payments`** — `Idempotency-Key` je kontraktem **vyžadován** a přeposílá se, aby retry aplikace přehrál a neduplikoval.
- **`POST /sca/challenges`** — `Idempotency-Key` je volitelný a přeposílá se, je-li přítomen.
- **`POST /onboarding/start`** — edge generuje čerstvý klíč na každé volání (každý pokus o onboarding je odlišná party); stabilní klíč od klienta je budoucí vylepšení.
- Prázdný/chybějící klíč na přeposílaném POSTu spadne na edge-generované UUID, aby byl upstream kontrakt vždy splněn.

## Přehled endpointů

Všechny cesty jsou pod `/customer/v1`. Scopy jsou OAuth scopy deklarované v `openapi.yaml`.

| Metoda & cesta | Scope | Poznámky |
|---|---|---|
| `POST /credit-applications/{applicationId}/decline-review` | žádný | Žádost o lidský přezkum automatického zamítnutí; žadatelem je volající, nebo firma z `X-Acting-For` s ověřeným mandátem. Vyžaduje idempotency klíč. Text z upstreamu se nepředává: 409 nese kód `reason` a každá nezdokumentovaná odpověď Lendingu je 502. Aplikace to nesmí nabízet před #19273 |
| `GET /accounts` | `accounts:read` | vypsat účty volajícího; volitelný query parametr `cursor` (beze změny předán account-service). Účty sdílené s volajícím (AKTIVNÍ delegace s právem čtení) se přidají do `data` jen na první stránce (bez `cursor`), mají `sharedWithMe: true` a zvyšují `pagination.totalCount`; jsou mimo kurzorové stránkování |
| `GET /accounts/{accountId}` | `accounts:read` | 403 pokud není vlastník |
| `GET /me/protected-account` | `accounts:read` | Pouze vlastní relace aplikace první strany; zastupování, delegované tokeny a cizí klienti dostanou 403. Vlastní party pochází pouze z claimu `party_id`; odpověď má striktní projekci. Upstream 404 s kódem `PROTECTION_PARTY_NOT_FOUND` se změní na `{"protected":false,"status":"NONE"}`, každá jiná upstream chyba včetně jiného 404 a neověřitelného sloučení party na holé 502. `NONE` může být po sloučení stran až 300 sekund neaktuální; tak dlouho platí ověřená odpověď „nesloučeno“. |
| `GET /me/protected-account/accounts/{accountId}` | `accounts:read` | 200 pouze pro vlastní určený účet volajícího; ostatní ID účtů včetně neplatného UUID vrátí stejné 404 |
| `GET /balances/{accountId}` | `accounts:read` | 403 pokud není vlastník; odpověď je `{"balances": [...]}`, položka za měnu (ne holé pole) |
| `GET, PUT /balances/{accountId}/{currency}/low-balance-alert` | `accounts:read` / `accounts:write` | Jen vlastník; PUT nastaví `enabled`, `threshold`, `rearmMargin`; GET je 404 do nastavení. Odesílání je ve výchozím stavu vypnuté a používá jen zprávu v aplikaci. |
| `GET /transactions?accountId=&limit=&cursor=` | `accounts:read` | vlastnictví vynuceno; `cursor` URL-enkódovaný |
| `GET /statements/{accountId}` | `accounts:read` | seznam období uzávěrek |
| `GET /statements/{accountId}/{currency}/{legalSequence}?format=` | `accounts:read` | render camt.053 / MT940 / PDF; format & currency v allow-listu |
| `GET /notifications?limit=&page=` | `accounts:read` | stránkovaný feed podle party, celkový a přesný nepřečtený počet |
| `GET /notifications/unified?limit=&partyId=&cursor=` | `accounts:read` | nejnovějších 1–100 položek osoby a aktuálně zastupovaných firem; volitelný filtr oprávněného profilu a keyset kurzor `nextCursor` (neplatný kurzor = 400) |
| `GET /notifications/{id}?partyId=` | `accounts:read` | detail; původní `partyId` z jednotného seznamu vybere oprávněný profil |
| `PATCH /notifications/{id}/read?partyId=` | `accounts:read` | označí notifikaci oprávněného profilu jako přečtenou |
| `PATCH /notifications/read-all?partyId=` | `accounts:read` | označí všechny notifikace vybraného nebo oprávněného profilu jako přečtené |
| `GET /profile` | `accounts:read` | vlastní profil party volajícího |
| `POST /domestic-payments` | `payments:initiate` | obohaceno; `Idempotency-Key` vyžadován |
| `POST /sepa-payments` | `payments:initiate` | obohaceno; `Idempotency-Key` vyžadován |
| `POST /sca/parties/{partyId}/devices` | `sca:enroll-device` | 403 pokud partyId ≠ party z JWT |
| `POST /sca/challenges` | `sca:decide` | partyId injektován z JWT |
| `GET /sca/challenges/{id}` | `sca:decide` | stav challenge; jen vlastní, jinak `404` |
| `POST /sca/challenges/{id}/decision` | `sca:decide` | zaznamenat rozhodnutí zařízení |
| `POST /devices` | `accounts:read` | registrovat push token; partyId z JWT |
| `GET /devices` | `accounts:read` | vypsat zařízení (tokeny se nikdy nevrací) |
| `POST /onboarding/start` | *(anonymní)* | vytvořit party `PENDING_ACTIVATION` |
| `POST /onboarding/account` | `accounts:read` | otevřít první účet po KYC bráně |
| `GET /products/term-deposits` | `accounts:read` | zobrazit aktivní veřejné nabídky termínovaných vkladů |
| `GET /products/term-deposits/{productId}` | `accounts:read` | detail nabídky a podmínek |
| `POST /term-deposits` | `accounts:read` | založit účet termínovaného vkladu po KYC |
| `GET /holdings` | `wealth:read` | deklarovaná aktiva a závazky mimo banku (ADR-0301) |
| `POST /holdings` | `wealth:write` | deklarovat aktivum; zdroj ocenění je vždy `CUSTOMER_DECLARED` |
| `GET /holdings/{holdingId}` | `wealth:read` | 404, pokud ho volající nevlastní |
| `PUT /holdings/{holdingId}/valuation` | `wealth:write` | přecenit; předchozí hodnota zůstává v historii |
| `GET /holdings/{holdingId}/valuations` | `wealth:read` | historie ocenění, nejnovější první |
| `DELETE /holdings/{holdingId}` | `wealth:write` | stáhnout; 409 `HOLDING_LOCKED`, dokud je zastavené |

Customer Edge vrací ACTIVE pouze tehdy, když služba Account potvrdí stav zřízení, příznak ochrany a platné ID určeného účtu. Nekonzistentní odpověď služby Account vede v obou pohledech k odpovědi 502 bez ukládání do mezipaměti. Pohled na konkrétní účet vrací 404 pro jiný účet než ověřený určený účet.

Oznámení k návrhu platby z AI asistenta mohou v obou seznamech a v detailu s původním `partyId` obsahovat `proposalId`. Podle něj aplikace otevře návrh ke kontrole a podpisu.

### Jednotný seznam notifikací

Bez `partyId` se spojí notifikace přihlášené osoby a všech firem z aktuálního seznamu mandátů. Každá položka nese své původní `partyId`; při otevření nebo označení firemní položky jako přečtené jej předejte příslušnému endpointu. Výslovný filtr `partyId` musí patřit osobě nebo platnému mandátu. Odpověď obsahuje až 100 položek s `page: 0` a neprůhledný `nextCursor`; pro starší položky jej pošlete zpět jako `cursor`. Kurzor je vázán na sadu oprávněných profilů, takže změna mandátů nebo filtru vyžaduje začít znovu, a nové příchozí položky starší stránku neposunou. Neplatný nebo cizí kurzor vrací 400. Stránka s kurzorem vrací 502, pokud poskytovatel notifikací nepotvrdí keyset režim, aby rolling nasazení tiše neopakovalo první stránku. `total` a `unreadCount` jsou součty odpovědí jednotlivých profilů pozorovaných během požadavku, nikoli atomický snímek při souběžných zápisech. Nedostupný seznam mandátů vrací 503, cizí filtr 403 a selhání či nesoulad profilu v některém feedu 502 bez částečných položek.

## Vybrané requesty

### Iniciace tuzemské platby (obohaceno)

Aplikace pošle lehké tělo; edge dohledá debtorův IBAN→BBAN + právní jméno a přepošle plnou instrukci.

```http
POST /customer/v1/domestic-payments
Authorization: Bearer <zákaznický JWT>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b
Content-Type: application/json

{
  "debtorAccountId": "11111111-1111-1111-1111-111111111111",
  "amount": "250.00",
  "currency": "CZK",
  "creditorAccountNumber": "2000145399/0800",
  "creditorName": "Jan Novák",
  "variableSymbol": "12345",
  "reference": "Faktura 2026-1"
}
```

Edge obohatí `debtorAccountNumber`/`debtorBankCode` (z českého IBANu účtu), `debtorName` (party-service), rozdělí kredit `number/bankcode`, namapuje `reference`→`messageForPayee`, nastaví `priority=STANDARD` a přepošle na `domestic-payment-service`. Peníze se nehýbou — iniciace jen vytvoří a proscreenuje; settlement je pod SCA.

Domácí platební rail přijímá pouze CZK. Jiná měna vrátí `400 CURRENCY_NOT_ALLOWED` ještě před dohledáním účtu, rezervací delegovaného limitu nebo SCA; `Idempotency-Key` zůstane použitelný pro platný pokus. Volající bez práva odepsat peníze dostane stejnou odpověď `403` bez ohledu na existenci účtu či delegace, takže odpověď jejich existenci neprozrazuje.

**Delegované platby a rezervace limitu (#16000).** Platba zmocněnce nejprve rezervuje svou částku proti kumulativnímu limitu zmocnění v delegation-service. Při `openbank.edge.delegated-payment-bound-create.enabled=false` (výchozí) edge založí platbu běžnou domácí cestou a rezervaci potvrdí, jakmile ji rail přijme, takže platba později ZAMÍTNUTÁ nebo ZRUŠENÁ limit dál spotřebovává. Se zapnutým přepínačem edge založí platbu cestou domestic-payment vázanou na rezervaci, s vlastním `Idempotency-Key` rezervace, a nikdy ji nepotvrzuje: rezervaci vypořádá výsledek platby v delegation-service, takže zamítnutá platba limit vrátí. Odmítnuté navázání vrátí `409 PAYMENT_NOT_ACCEPTED`; edge rezervaci sám uvolní jen tehdy, když odmítnutí railu dokazuje, že nic nebylo navázáno, a rezervace není replay, jinak ji vypořádá delegation-service; rail, který ještě není připraven, se zkouší znovu (omezeně, podle `Retry-After`) a pak vrátí `503 PAYMENT_TEMPORARILY_UNAVAILABLE` s uvolněnou rezervací (opakujte s novým klíčem); ztracená odpověď railu je `503 PAYMENT_STATUS_UNKNOWN` s ponechanou rezervací (opakujte se stejným klíčem). Platby vlastníka se nemění. Přepínač zapněte až po nasazení konzumenta výsledků v delegation-service a vázané cesty railu.

**Odvolané zmocnění při vázaném založení.** Když rail odmítne vázané založení delegované platby kódem `DELEGATION_AUTHORITY_WITHDRAWN` (zmocnění bylo po rezervaci odvoláno nebo pozastaveno), nic nebylo navázáno, a edge proto rezervaci limitu uvolní právě jednou, bez opakování; zákazník dostane neutrální `409 PAYMENT_NOT_ACCEPTED` bez jakýchkoli údajů o zmocnění. Rezervace, která je replay (`X-Idempotency-Replayed`), se neuvolňuje; vypořádá ji delegation-service.

### Začátek onboardingu (anonymně)

```http
POST /customer/v1/onboarding/start
Content-Type: application/json

{ "partyType": "INDIVIDUAL", "legalName": "Jana Nováková", "email": "jana@example.com" }
```

```http
201 Created
{ "partyId": "…", "status": "PENDING_ACTIVATION" }
```

### Otevření prvního účtu po KYC

`POST /onboarding/account` vyžaduje `ROLE_CUSTOMER`. Edge načte party z party-service a přepošle na account-service **jen pokud `status == ACTIVE`**, přičemž injektuje `partyId` z JWT.

### Termínované vklady

Aplikace nabídky načte přes `GET /products/term-deposits`; edge z operátorského katalogu propustí
jen produkty `ACTIVE`, veřejné a platné k dnešnímu dni. Nabídka obsahuje sazbu, pevnou délku,
limity vkladu, podmínky předčasného výběru a odkazy na podmínky. Pro založení se volá
`POST /term-deposits` pouze s `{ "productId": "…" }` a hlavičkou `Idempotency-Key`. Edge odvodí
`TERM_DEPOSIT` i měnu z nabídky, nikoli z klientského JSONu, a použije stejnou KYC bránu `ACTIVE`
i autoritativní jméno jako u založení účtu. Založení účtu je oddělené od jeho financování: aplikace
pak použije běžný tok financování účtu.

### Koncepty firemních hromadných plateb

`/business/payment-batches` vypisuje a zakládá koncepty, `/{id}` vrací detail a
`/{id}/items` nahrazuje položky. Endpointy jsou ve výchozím stavu vypnuté pomocí
`openbank.edge.business-payment-batches.enabled=false` a do zapnutí vracejí 404.
Vyžadují zákaznický token a `X-Acting-For` s firmou, pro kterou má volající člověk
aktivní oprávnění. Edge odvodí člověka i firmu z tokenu a oprávnění; tělo požadavku je
neurčuje. Identitu obou stran předá službě domestic-payment se služebním tokenem.
Koncept platbu neodesílá ani neprovádí.

Založení vyžaduje `Idempotency-Key` (1–128 znaků). Přesné opakování vrací 200 se
stejným konceptem, jiné tělo pod stejným klíčem 409. Stránka seznamu má nejvýše 20
konceptů a stránka detailu nejvýše 20 položek. Nahrazení položek vyžaduje `If-Match`
s aktuální revizí; zastaralá revize vrací 409. Úspěšné odpovědi obsahují serverem
vypočtený počet položek, součet v nejmenších jednotkách, revizi a časová razítka podle
`openapi.yaml`.

## Důvody omezení

Účet, karta nebo sdílený přístup ukazují důvod jen tehdy, když jde o vlastní krok zákazníka nebo o běžný stav životního cyklu. `standing.reason` je `ACCOUNT_PENDING_ACTIVATION`, `ACCOUNT_DORMANT`, `ACCOUNT_CLOSED` nebo `ACCOUNT_FROZEN`. `blockedReason` je `LOST_OR_STOLEN`, `CUSTOMER_REQUEST` nebo null. `closedReason` je `SINGLE_USE_CONSUMED`, `VALIDITY_EXPIRED`, `LOST_OR_STOLEN`, `CUSTOMER_CANCEL`, `Revoked by grantor`, `Withdrawn by the customer in the app` nebo null. Když důvod chybí, klient zákazníka vyzve, aby kontaktoval banku. Karta nese jen pole uvedená ve schématu `Card`; `blockedAt` je vyplněné jen spolu s `blockedReason`.

Když odpověď o omezení nejde přečíst nebo obsahuje jedinou skalární hodnotu, brána vrátí `{}` a zachová původní stavový kód HTTP.

## Chybový model

Edge vrací malé JSON chybové obálky tvaru `{"error":"…"}`, které sám generuje, jinak **propouští status a tělo upstreamu beze změny**.

| HTTP | Kdy |
|---|---|
| 400 | vadné/neúplné tělo, špatná měna / debtorův IBAN / kredit účet, nepodporovaný formát výpisu |
| 401 | chybějící / neplatný zákaznický token (Quarkus OIDC challenge) |
| 403 | účet/debtor nevlastněný volajícím, nesoulad `partyId`, chybějící claim `party_id`/`sub` |
| 403 | `{"error":"…","code":"SERVICE_NOT_AVAILABLE"}` na kterékoli cestě — party relace je uzavřená; odhlásit, neopakovat |
| 404 | cesta není v allow-listu; party nenalezena u `POST /onboarding/account` |
| 422 | `POST /onboarding/account` — KYC neschváleno (stav party ≠ `ACTIVE`) |
| 502 | selhání transportu upstreamu (`{"error":"upstream unavailable"}`) nebo party-service nevrátil id při onboardingu |
| *passthrough* | jakýkoli jiný status/tělo vrácené doslova z upstream služby |

Na cestách pro platby, převody a úvěry smí být částka číslo JSON nebo desetinný řetězec, nejvýše 30 znaků, 15 celých a 14 desetinných míst. Cokoli jiného je `400`, ještě před zápisem do dalších služeb a před SCA. Platba SWIFT a směna mezi kapsami používají počet desetinných míst dané měny (EUR 2, JPY 0, KWD 3): neznámá měna nebo nenulová číslice navíc je také `400`.

## Události

**Žádné.** Edge je bezstavová proxy — nevlastní outbox a nepublikuje doménové události. Audit-relevantní události vydávají upstream služby, které volá (account, payment, sca, party).

Publikuje však zákaznické auditní a telemetrické záznamy popsané v `openbank-contracts/openbank-customer-edge/asyncapi.yaml`. Zákaznické auditní události (`openbank.customer.audit`) mají PLOCHÉ tělo popsané schématem `AuditEvent` s `eventId` vytvářeným producentem. Streamy credit-funnel, onboarding-funnel a feedback používají vlastní obálky (`CreditFunnelEnvelope`, `OnboardingFunnelEnvelope`, `FeedbackEnvelope`, postavené na `AnalyticsEnvelope`). `EdgeAsyncApiPublisherSchemaTest` hlídá, že každá zpráva AsyncAPI projde validací proti schématu, na které odkazuje, když ji vydá skutečný publisher.

## Verzování

- **Zákaznická verze API v URL** (`/customer/v1`). OpenAPI `info.version` (`1.88.0`) je osa API kontraktu (ADR-0048), nezávislá na release verzi `version.txt` (`0.9.0`).
- Upstream volání míří na vlastní `/api/v1` každé služby.
- **OpenAPI diff** v CI hlídá breaking změny bez bumpu kontraktu.

## Veřejné texty stavů mobilní aplikace

Anonymní `GET /customer/v1/app-copy` vrací pouze `{version, messages}` ze zveřejněného komunikačního stylu pro klienty. Neobsahuje osobní údaje ani interní instrukce persony. Zveřejněné odpovědi lze ukládat do cache na 60 sekund. Chybějící nebo vyřazená publikace vrací verzi nula a prázdnou mapu, což výslovně ruší klientské přepisy.

Adresa komunikační služby se dodává při běhu přes `COMMUNICATION_SERVICE_URL`. Chybějící konfigurace nebo nedostupná služba vrací 503; neplatný dokument vrací 502. Klient v obou případech zachová ověřené uložené nebo vestavěné texty a tímto volitelným požadavkem neblokuje spuštění. Volání používá identitu služby bez hlavičky klientské party.

## Podporované verze aplikace

`GET /customer/v1/app/version-policy` je anonymní. Aplikace ho volá před přihlášením, aby zjistila, zda je její verze ještě podporovaná. Každý volající dostane stejnou odpověď; cesta nemá žádný parametr a edge nevolá žádnou další službu. Volejte ji bez tokenu: relace uzavřené party tu dostane 403 jako na každé cestě. Odpověď lze ukládat do cache na pět minut.

```json
{"ios": {"minimumVersion": "1.4.0", "latestVersion": "1.10.2", "storeUrl": "https://apps.example/openbank"}, "android": {}}
```

Aplikace porovná `minimumVersion` se svou marketingovou verzí po částech jako čísla a zablokuje se jen tehdy, když je její verze nižší. Chybějící pole znamená žádný požadavek. Když volání selže nebo odpověď nejde přečíst, aplikace musí zůstat použitelná. Bez konfigurace jsou obě platformy prázdné. Jak minimum zvýšit: [Provoz](05-operations.cs.md#zvýšení-minimální-verze-aplikace).

## Zákaznické penzijní API (ADR-0334 S6)

`CustomerPensionResource` obsluhuje `/customer/v1/pension` a vyžaduje `ROLE_CUSTOMER` i příslušnou autorizační akci. Pension-service dostává identitu přihlášeného účastníka. Operace nad smlouvou nejprve ověřují `participantPartyId`; chybějící i cizí smlouva vrací 404. Čtení žádosti také převádí upstream 403 na 404.

- `GET /products` promítá penzijní nabídky katalogu; `POST /simulations` vrací ilustrativní projekci bez uzavření smlouvy. Simulace používá nový upstream klíč.
- `POST /applications` a `POST /transfers-in` zahajují onboarding. Datum narození a rezidence pocházejí ze záznamu party; neúplný profil vrací 422 `PARTY_PROFILE_INCOMPLETE`.
- Žádosti nabízejí detail, doporučení, dotazník, volbu strategie, přijetí KID, podpis a odstoupení. Podpis předává challenge pension-service, která ji spotřebuje vůči podkladům žádosti.
- Smlouvy nabízejí detail, pozastavení/obnovení, volbu strategie, platební referenci, příspěvkové mandáty a daňový přehled.
- `CustomerPensionChangeResource` doplňuje navazující toky z `docs/ux/pension-client-flows.md` (pension-service API 1.2.0): dotazník (sada otázek, rozpracované odpovědi, profil, upozornění a jejich potvrzení), náhled a změnu pravidelných příspěvků a obmyšlených, roční výpis a výpis výplaty, nárok na výplatu a nabídky, výběr a zrušení renty. Zrušení trvalého příkazu či inkasa je na `POST /contracts/{contractId}/contribution-mandates/{mandateId}/cancel`; stav státního příspěvku nese daňový přehled.
- Operace vázané na dokument (podpis žádosti, ukončení a výplata, změna strategie, zřízení a zrušení mandátu, změna příspěvků a obmyšlených, výběr a zrušení renty) edge challenge nespotřebovává; spotřebuje ji pension-service. Bez challenge odpoví 403 `SCA_REQUIRED` s přesným `pension-<operace>:<hash>`.
- Čtení převodů (`GET /pension/transfers` a detail převodu) převádí upstream 403 na 403 s kódem `PENSION_ACCESS_DENIED` (přístup k penzijním informacím byl odepřen). Čtení nemá challenge ani debetní účet, takže `PENSION_CHANGE_REFUSED` nikdy nevrací; ostatní upstream odpovědi se projektují beze změny.
- Ukončení a výplaty nabízejí nabídky, stav a podpis či potvrzení. `PUT /contracts/{contractId}/payouts/{payoutId}/account` předává SCA challenge pro odloženou změnu účtu; okamžik účinnosti určuje pension-service.

Penzijní změny s parametrem `Idempotency-Key` vyžadují neprázdný klíč volajícího: chybějící klíč odmítají a nenahrazují jej novým. Routy chráněné SCA vyžadují challenge header uvedený v OpenAPI. Podpis ukončení, potvrzení výplaty a změna výplatního účtu předávají challenge bez spotřebování v edge; upstream ověřuje podepsané podklady. Pozastavení/obnovení a odstoupení spotřebují challenge v edge (jmenný prostor `pension.<operace>:`).

Jde o implementované routy, nikoli důkaz nasazení upstream služeb. Předpoklady rolloutů pension-service a pension-fund-service i zbývající stuby sleduje #12350 a příslušné PR; ilustrativní projekce není zárukou investičního výnosu.

## Validace hodnot v URL upstream služeb

Kód měny tvoří tři velká ASCII písmena; kód země dvě ASCII písmena se zachováním velikosti. Identifikátor uloženého příjemce přijímá 1–34 ASCII písmen nebo číslic bez kontroly kontrolního součtu, aby bylo možné odstranit i dříve uložené hodnoty. Edge sestaví přijaté hodnoty z vlastní abecedy před vytvořením URL upstream služby. Neplatné hodnoty vrací HTTP 400 a do URL upstream služby se nedostanou.

### Rozpracované odpovědi penzijního dotazníku

Tělo obsahuje objekt `answers` s nejvýše 100 dvojicemi otázka/volba. Identifikátor
otázky i kód volby mají 1–64 ASCII písmen, číslic, podtržítek, teček nebo pomlček;
hodnota volby musí být řetězec. Volný text, pole a číselné odpovědi se odmítnou
místo předání ke skórování. Edge sestaví odchozí tělo z přijatých polí a zachová
pořadí zadaných odpovědí.

## Dohledání domácí platby po timeoutu

Zavolejte `POST /customer/v1/domestic-payments/submissions/lookup` s původní hlavičkou
`Idempotency-Key` a tělem JSON s `debtorAccountId`. U firemní platby zachovejte původní
kontext `X-Acting-For`. Pokud se na delegovaný účet vztahuje více pověření, přidejte
původní částku v CZK jako `amount`.

`FOUND` obsahuje trvalé `paymentId` a aktuální `status`. Při `UNKNOWN` ponechte
upozornění na neověřený stav a nezadávejte novou platbu. Dohledání nespotřebovává SCA
a nevytváří platební příkaz.

U firemní platby čekající na další podpis použijte `POST /customer/v1/domestic-payments/submissions/approval-lookup`
se stejným klíčem, účtem, firemním profilem a původní částkou. Dohledání vrátí ID schválení a jeho
aktuální stav, pokud existuje uložený záznam. Dokud výsledek odeslání nelze doložit, schválení
zůstává `APPROVED`. Stav `RELEASED` obsahuje uložené ID platby nebo ID dohledané u platební služby
podle stejného oprávnění k účtu, ID schválení a původního klíče. Stav potvrzuje přijetí příkazu
platební službou. Vypořádání má vlastní stav platby.

U nového firemního příkazu se před SCA trvale uloží vazba klíče na oprávnění k účtu,
obsah příkazu a způsob zpracování. Přesná desetinná částka ze vstupního JSON se zachová až do
schválení a odeslání. Změněný obsah, jiné oprávnění nebo pravidlo podpisů,
které už původní způsob nepovoluje, vede k odpovědi `409`. Po timeoutu použijte dohledání.

## Platební symboly (#16748)

`variableSymbol` a `specificSymbol` musí mít 1-10 číslic ASCII a `constantSymbol` 1-4 (`CzechPaymentSymbol` z libs-domain; KS odpovídá sloupci v domestic-payment); prázdná hodnota znamená, že symbol chybí. Cokoli jiného je odmítnuto s 400 dřív, než požadavek pokračuje.

## Schválení platebních návrhů z MCP v aplikaci (ADR-0383 D6)

Připojený MCP klient může platbu pouze navrhnout; rozhoduje zákazník v aplikaci. Trasy: `GET /mcp-proposals`, `GET /mcp-proposals/{id}`, `POST /mcp-proposals/{id}/reject` a `POST /mcp-proposals/{id}/approve`. Odpovídají pouze vlastní aplikační session zákazníka (`azp` `openbank-app`, bez `act`); jinak 403. Návrhy se čtou z delegation-service podle strany z tokenu a výpadek úložiště je 503, nikdy ne „nenalezeno".

`approve` přijímá `{ "payloadSha256" }` (64 hex znaků) a hlavičku `X-SCA-Challenge-Id`. Dříve, než se spotřebuje jakákoli výzva, edge přepočítá kanonický SHA-256 z uložené instrukce a odmítne s 409, pokud návrh není `PENDING` (nebo `APPROVED` bez platby), vypršel, je poškozený, má neplatný uložený hash nebo se dodaný hash liší. Debetní účet musí patřit zákazníkovi.

SCA výzva musí být schvalovací a její dynamic linking musí pokrývat částku, měnu a příjemce plus `approvalRequestId` (`mcp-proposal:<id>`) a `payloadSha256`; žádná výjimka ze SCA neplatí. Pořadí: spotřebování výzvy, schválení v úložišti, poté vytvoření tuzemské nebo SEPA platby jako vlastní platby zákazníka sestavené pouze z uložené instrukce. `Idempotency-Key` platby je `mcp-proposal-<id>`, takže opakování po neúspěšné platbě (nutná nová SCA) platbu zopakuje, nikdy ji nezdvojí. Vytvořená platba se poté zapíše k návrhu jako provedená.

Auditní události: `CUSTOMER_MCP_PROPOSAL_APPROVED` po schválení v úložišti, `CUSTOMER_MCP_PROPOSAL_EXECUTION_UNRECORDED`, když platba existuje, ale úložiště provedení nezaznamenalo (návrh zůstává `APPROVED` do odsouhlasení), a `CUSTOMER_MCP_PROPOSAL_REFUSED` pro odmítnuté schválení.

## Nativní passkey pro MCP Connect V2

Bankovní aplikace převezme jednorázovou žádost přes
`POST /mcp/connect-requests-v2/native-handoff/claim`. Po potvrzení výběru účtů vrátí
`POST /mcp/connect-requests-v2/{requestRef}/native-passkey/begin` krátkodobou výzvu WebAuthn.
Odpovídající endpoint `/native-passkey/complete` zaznamená ověření u bankovní autority
a vrátí stav 204. Samostatné schválení SCA zůstává povinné. Nativní Connect je ve výchozím
nastavení vypnutý.

Po zapnutí nativního Connect může zákazník ve vlastní nativní relaci zobrazit svá připojení
pomocí `GET /mcp/connections` a odvolat konkrétní připojení přes
`POST /mcp/connections/{connectionId}/revoke`. Edge odvodí identitu zákazníka z ověřené relace
a Delegation ověří vlastnictví připojení. Úspěšné odvolání vrací 204. Připojení mimo rozsah
zákazníka vrací 404. Při opakování požadavku zůstává klíčem idempotence stejné ID připojení.

Každé připojení v seznamu nese také volitelné `clientName` (zobrazovaný název zachycený při
udělení přístupu) a `lastUsedAtEpochSecond` (poslední volání nástroje, zpožděné nejvýše asi
o 5 minut); obě pole jsou null, pokud nejsou známa.
`GET /mcp/connections/{connectionId}/activity?limit=&cursor=` vrací nedávná volání nástrojů
daného připojení od nejnovějšího: nástroj, oprávnění, výsledek
(`ALLOWED`/`DENIED`/`FAILED`/`PROPOSED`) a čas, nikdy argumenty ani výsledky. `limit` je 1-100
(výchozí 50) a `cursor` je `nextCursor` předchozí stránky; neplatná hodnota vrací 400 ještě před
voláním Delegation. Neznámé nebo cizí připojení vrací 404 a nedostupná či chybná odpověď 503.
Volat smí jen vlastní aplikační relace zákazníka.

## Ověření příjemce u SEPA plateb (#15759)

Se zapnutým `openbank.edge.payee-verification.enforce` (výchozí stav je vypnuto) ověří `POST /sepa-payments`,
`POST /sepa-instant` a schválení SEPA návrhu příjemce dřív, než se cokoli autorizuje:

1. Bez shody je odpověď `409 PAYEE_CONFIRMATION_REQUIRED` s `payeeVerification.outcome`. Zobrazte ji. Pokud zákazník
   pokračuje, pošlete tento výsledek jako `payeeConfirmation`.
2. Nad vráceným `scaLinking` spolu s částkou, měnou a příjemcem založte schvalovací výzvu (APPROVAL) a volání s ní
   zopakujte. Při shodě se krok 1 přeskočí; `scaLinking` pak nese odpověď `403 SCA_REQUIRED`.

Edge ověřuje znovu při každém volání. Když se výsledek změní, potvrzení ani výzva už neplatí. `not_verifiable` a
`unavailable` nikdy neznamenají, že jméno souhlasí. Platbu uvolní jen spotřebovaná výzva s účelem `APPROVAL`.

`400 PAYEE_DETAILS_INVALID` znamená, že IBAN nebo jméno příjemce má chybný tvar. Zákazník údaj opraví; není co
potvrzovat. Pozdržená firemní platba nese výsledek v `payload.payeeVerification` a `summaryText` schválení ho řekne
každému spolupodepisujícímu.

Spolupodepisující podepisuje částku s přesně dvěma desetinnými místy v každé měně: `1284` v `payload` schválení se
podepisuje jako `1284.00`. Platba, která potřebuje víc podpisů a má víc než dvě desetinná místa, proto skončí odpovědí
`400 AMOUNT_SCALE_EXCEEDED` dřív, než se spotřebuje výzva. Domácí firemní platba tak skončí bez ohledu na počet
podpisů a její `Idempotency-Key` zůstane nepoužitý, takže opravená platba ho smí použít znovu.

## Vyhledání účtu příjemce v adresáři

`POST /customer/v1/directory/payee` vybírá účet, na který dorazí platba kontaktu, ze seznamu účtů
příjemce v account-service. Seznam je stránkovaný objekt (`data` a `pagination`); holé pole i obálka
`items` se čtou stejně, takže změna obálky na straně služby nemůže tiše proměnit každé vyhledání
v odpověď „žádný příjemce pro toto číslo“.

### Firemní platba příjemci poblízku nebo kontaktu

Zákazník vidí a podepisuje maskovaný účet. customer-edge zjistí účet z platební relace, uloží celé číslo do požadavku na schválení a sdělí to službě delegation-service (`creditorFromPaymentSession`).

## Zdroje čistého jmění

`GET /customer/v1/net-worth` čte hotovost z account-service (prvních 50 účtů volajícího; je-li jich víc, větev
nese `truncated`) a `bookedAmount` každé kapsy z balance-service. Hodnota, kterou nelze přečíst, označí svou
větev jako `UNAVAILABLE`, nikdy se nepočítá jako nula.

Úvěry se počítají částkou `outstandingPrincipal` z lending-service, v měně úvěru a bez úroků. Úvěr, na kterém
zákazník nic nedluží, se neuvádí. Když lending-service částku neumí uvést, třeba u odepsaného úvěru, je větev
`LOANS` `UNAVAILABLE` a `totals.complete` je `false`.

## Pohledávky firmy ve faktoringu

Přístup je uzavřený, dokud banka neověří vazbu na dodavatele a neudělí člověku
jednajícímu za firmu oprávnění `business.factoring.read`. Použijte přímou zákaznickou
relaci a právě jednu hlavičku `X-Acting-For` s UUID firmy. U obou dotazů edge ověří
aktuální oprávnění k zastupování. Identitu člověka a firmy předá dál na základě
ověřené relace a oprávnění.

Přístup uděluje banka v `FACTORING_READ_GRANTS`. Je to čárkami oddělený seznam dvojic
UUID `člověk:firma`, uložený v Secretu, protože identifikuje zákazníky. S prázdným
seznamem zůstávají cesty zavřené a vracejí 403. Totéž platí, když chybí
`FACTORING_SERVICE_URL`. Factoring-service má vlastní oprávnění a firmu znovu ověří
v KYB. Po změně seznamu restartujte pody.

- `GET /customer/v1/business/factoring/receivables` vrátí až 20 faktur seřazených
  podle splatnosti a poté podle ID. Začněte od nuly. Dokud je `hasMore` rovno
  `true`, přičtěte k parametru `offset` pro další stránku 20. Nejvyšší povolená
  hodnota je 100000.
- `GET /customer/v1/business/factoring/receivables/{id}/estimate` přijímá ID ze
  seznamu dané firmy. U neexistující faktury i u faktury mimo ověřený rámec vrátí
  404. Při `available: false` nezobrazujte žádné částky. Jinak uveďte zálohu,
  poplatek a podmíněné uvolnění rezervy v CZK jako orientační výpočet.

Odpovědi neukládejte do mezipaměti. Výpočet nic neschvaluje ani nerezervuje peníze.
