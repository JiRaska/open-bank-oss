# API

REST kontrakt je definován v [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1, `info.version` 1.21.0) a servírován z `TransactionResource`. Všechny cesty jsou pod `/api/v1` (`openbank.api.version = 1`, ADR-0048). `X-API-Version` / `X-Service-Version` a `/api/v1/info` servíruje `openbank-libs`.

> Poznámka: `servers` v `openapi.yaml` uvádí pro lokální vývoj port 8101, ale běžící aplikace se váže na **8102** (`application.yaml`). POST iniciační endpoint je implementován v `TransactionResource`, ale zatím není vyjmenován v `openapi.yaml` — kontrakt pro `POST /api/v1/transactions` berte jako zdokumentovaný zde, dokud nebude spec přegenerován (TBD).

## Endpointy

| Metoda | Cesta | Auth (role) | Účel |
|---|---|---|---|
| `GET` | `/api/v1/transactions?accountId&limit&cursor` | SERVICE, VIEWER, OPERATOR, ADMIN | Výpis transakcí účtu, cursor stránkování |
| `GET` | `/api/v1/transactions/search` | SERVICE, VIEWER, OPERATOR, ADMIN | Vyhledávání podle BIAN (IBAN/BBAN/reference/protistrana/částka/datum/…) |
| `GET` | `/api/v1/transactions/{transactionId}` | SERVICE, VIEWER, OPERATOR, ADMIN | Načtení jedné transakce podle id |
| `POST` | `/api/v1/transactions` | OPERATOR | Iniciace transakce (řídí platební ságu) |

Všechna čtení jsou autentizovaná — neexistuje **žádný `@PermitAll` endpoint** (K7 / ADR-0018): historie transakcí jsou finanční data zákazníka a vyhledávací endpoint dotazuje podle IBAN/částky/protistrany, takže je gatovaný na servisní volající plus viewery/operátory/adminy. Vynucení je zajištěno `TransactionSecurityContractTest`.

## Record-only — `POST /api/v1/transactions/record-only` (ADR-0392)

Zapíše dokončenou transakci k účetnímu zápisu, který už je v ledgeru zaúčtovaný. Sama nic neúčtuje. Volat ji smějí jen služby interest, billing a factoring. Factoring smí zapsat jen syntetické účetní zápisy a jen pro nastavené dvojice účtu a typu. Úplný popis je v `03-api.en.md`.

Pole `producer` v odpovědi a pole `code` v těle chyby mají otevřený výčet: nové hodnoty mohou přibýt bez nové hlavní verze API. Klient musí přijmout i `producer`, který nezná. U neznámého `code` se rozhodne podle HTTP stavu a pole `retryable`.

## Výpis — `GET /api/v1/transactions`

Query parametry: `accountId` (uuid, povinný), `limit` (default 20, **nejméně 1**, jinak `400`; nad 200 se použije 200), `cursor` (neprůhledný, base64 posledního id).

Odpověď `200` — `TransactionPage`:

```json
{
  "data": [ { "...": "TransactionResponse" } ],
  "pagination": { "limit": 20, "hasNextPage": true, "nextCursor": "…", "previousCursor": null, "totalCount": null }
}
```

Cursor stránkování používá `libs.api.pagination.CursorEncoder`; služba načte `limit + 1` řádků pro výpočet `hasNextPage` a `nextCursor` vrací jen pokud existují další stránky. Řadí se podle `initiatedAt` sestupně, pak podle id sestupně, a stránka začíná za transakcí z cursoru, takže transakce zaúčtovaná mezi dvěma požadavky žádný řádek nezopakuje ani neskryje. Cursor musí označovat transakci téhož `accountId`; jiný nebo poškozený cursor vrací `400`. Spec `hasMore` dál deklaruje jen proto, že odstranění publikované vlastnosti odpovědi je breaking (oasdiff); server ho nikdy neposílal.

## Vyhledávání — `GET /api/v1/transactions/search`

Volitelné filtry: `accountId`, `iban`, `bban`, `referenceNumber`, `endToEndId`, `counterparty`, `status` (`PENDING|COMPLETED|REVERSED|FAILED`), `type` (`CREDIT|DEBIT|REVERSAL|FEE`), `dateFrom`, `dateTo` (ISO datum), `amountMin`, `amountMax`, `channel`, `limit` (default 50, **omezeno na 1..200**), `offset` (default 0, omezeno ≥ 0).

Výsledky jsou řazené podle `initiatedAt` sestupně, potom podle `id` sestupně, takže transakce se stejným časem si mezi dvěma stránkami `offset` drží pořadí.

Odpověď `200` — `TransactionSearchResult`:

```json
{ "data": [ … ], "count": 12, "limit": 50, "offset": 0 }
```

Neparsovatelné hodnoty `status`/`type` jsou ignorovány (považovány za žádný filtr), nikoli odmítnuty.

Výsledky jsou řazené od nejnovějšího podle času iniciace a pak podle id, takže řádky se stejným časem drží při stránkování přes `offset` jedno místo.

## Načtení — `GET /api/v1/transactions/{transactionId}`

Odpověď `200` — `TransactionResponse`; `404` (`ApiError`) když nenalezeno (mapováno z `TransactionNotFoundException`).

## Iniciace — `POST /api/v1/transactions`

Tělo požadavku (`InitiateTransactionRequest`):

```json
{
  "idempotencyKey": "string (povinný)",
  "type": "DEBIT|CREDIT|TRANSFER|FEE|INTEREST|REVERSAL|ADJUSTMENT",
  "sourceAccountId": "uuid | null",
  "targetAccountId": "uuid | null",
  "amount": 100.00,
  "currencyCode": "CZK",
  "baseCurrencyCode": "EUR | null",
  "description": "string | null",
  "valueDate": "2026-06-09"
}
```

Při úspěchu → `201 Created` s `Location: /api/v1/transactions/{id}` a tělem `TransactionResponse`. Volání spustí platební ságu synchronně, takže vrácený `status` je už terminální (`COMPLETED` nebo `FAILED`).

Zaúčtování s `targetAccountId` připíše částku na tento účet. Než se cokoli uloží, transaction-service přečte zveřejněný standing účtu. Rozhodnutí se řídí tímto standingem (#19363): `ACTIVE` a `DORMANT` lze připsat; `CLOSED`, `FROZEN` a `PENDING_ACTIVATION` ne. Stejně se odmítne omezení, které nastaví `mayCredit` na false. Odmítnutí je `422` `TARGET_ACCOUNT_NOT_CREDITABLE` a nic se nezaúčtuje. Když standing nelze přečíst, odpověď je `503` a volající může požadavek zopakovat. Shodný replay už existujícího zaúčtování se vrátí bez nového čtení standingu.

Reverse připíše částku na původní zdrojový účet. Standing tohoto refund účtu se čte dřív, než se originál označí `REVERSED`. Známé `mayCredit: false` odpoví `422` a originál zůstane `COMPLETED`. Non-branch reverse odpoví `503`, když standing nelze přečíst. Branch reverse při nečitelném standingu zachová potvrzenou trasu a pořád odmítne refund účet, jehož standing kredit známě zakazuje.

Příchozí externí kredity tato služba dnes nepřijímá. Budoucí příjem musí platbu vrátit, nikoli opakovat `422`.

### TransactionResponse

| Pole | Typ | Poznámky |
|---|---|---|
| `id` | uuid | |
| `referenceNumber` | string | generované `TXN<epochMillis><rand>` |
| `type` | string | TransactionType |
| `sourceAccountId` / `targetAccountId` | uuid? | |
| `amount` | number | |
| `currencyCode` | string | ISO 4217 |
| `status` | string | TransactionStatus |
| `description` | string? | |
| `valueDate` / `bookingDate` | date | určeno `SettlementDateResolver` |
| `initiatedAt` / `completedAt` | date-time | `completedAt` null dokud není terminální |

## Idempotence

- Volající dodá `idempotencyKey` v iniciačním požadavku. Replay vrátí **existující** transakci (`findByIdempotencyKey`) — žádné duplicitní zaúčtování.
- Opakovaný požadavek musí mít stejný typ, účty, částku, měnu, iniciující stranu a měnu zúčtování. Pokud požadavek mezi měnami fixuje částku zúčtování, porovnává se ta místo částky platby. Klíč vázaný na jiný požadavek vrací `409` (`IDEMPOTENCY_KEY_REUSED`).
- Vynuceno v DB přes `uq_transactions_idempotency (idempotency_key, booking_date)` a `uq_payment_sagas_idempotency (idempotency_key)`.
- Downstream zaúčtování v ledgeru je samo idempotentní (klíč `workflow-{id}-ledger` u běžné platby, `payment:{id}` u platby na pobočce).

## Model chyb

Chyby následují sdílené `CommonExceptionMappers` z `openbank-libs`:

| Výjimka | HTTP | Tělo |
|---|---|---|
| `IllegalArgumentException` (malformovaný vstup) | `400` | `VALIDATION_ERROR` |
| `IllegalStateException` (porušený invariant, např. nekladná částka) | `422` | `BUSINESS_RULE_VIOLATION` |
| `TransactionNotFoundException` | `404` | `{ "error": "…" }` (lokální mapper) |
| `FxRateUnavailableException` | propagováno → 5xx | žádný FX kurz pro zúčtování v jiné měně |
| jakákoli jiná `Exception` | `500` | korelačně uvědomělý `GenericExceptionMapper` |

## Reverzace — `POST /api/v1/transactions/{transactionId}/reverse`

Mimo režim pobočky reverzace připíše peníze původnímu plátci a neodepíše je příjemci. Dokončená transakce, která má zdrojový i cílový účet, se proto odmítne kódem 422 a původní transakce zůstane `COMPLETED`. Dokončená transakce bez cílového účtu, například debet railu ve prospěch příjemce mimo banku, se dál reverzuje. Pobočkové reverzace mají vlastní cestu a odepisují příjemce.

Doménové invarianty, které musí vyjít jako 422, záměrně vyhazují `IllegalStateException` (`check(...)`), nikdy `IllegalArgumentException`, aby šly přes sdílený mapper bez kolize s lokálním (ADR-0049 D4).

## Verzování

- **Osa API kontraktu:** `openapi.yaml:info.version` (1.21.0); její major == URL `/api/v{N}` == `openbank.api.version` (1). Změna API klasifikuje svůj bump z OpenAPI diffu (ADR-0048).
- **Osa release:** `version.txt` (1.2.1), vlastní release-please — nezávislá na API ose.

## Měnová směna v rámci účtu

Vyhledávání transakcí vrací volitelné `exchangeLegs` u převodů mezi dvěma měnovými kapsami téhož účtu. Prodejní strana má směr `DBIT` a používá zaúčtovanou základní částku a měnu. Nákupní strana má směr `CRDT` a používá zaúčtovanou částku a měnu transakce. Pole `amount` a `currencyCode` na hlavní úrovni dál popisují nákupní stranu.
