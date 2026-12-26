# API

REST kontrakt je popsán v [`openapi.yaml`](../openapi.yaml) (OpenAPI **3.1.0**, `info.version: 1.0.0`, titul *Dispute Service API*). Všechny cesty jsou pod `/api/v1` (ADR-0048 — URL major odpovídá major verzi API kontraktu). Swagger UI je vystaveno na `/api/docs`.

> **Pozor na drift kontraktu:** commitnutý `openapi.yaml` uvádí `servers.url: http://localhost:8113`, ale služba se ve skutečnosti váže na **8135** (`application.yaml`). Schéma `OpenDisputeRequest` v `openapi.yaml` také vynechává `partyId` a `transactionDate`, které Kotlin DTO `OpenDisputeRequest` **vyžaduje**. Zdrojem pravdy je Kotlin kód; OpenAPI soubor potřebuje sladit (TBD).

## Báze a obsah

- **Base path:** `/api/v1/disputes`
- **Media type:** `application/json` (consumes & produces)
- **Autentizace:** Bearer JWT (Keycloak OIDC). Na úrovni třídy `@RolesAllowed("ROLE_VIEWER","ROLE_OPERATOR","ROLE_ADMIN","ROLE_API")`; čtení povolují `ROLE_VIEWER` a každý `GET` (`dispute.list` / `dispute.read`) kromě `/{id}/evidence/verify` (OPERATOR/ADMIN/API) navíc na úrovni metody `ROLE_AUDITOR` (admin-ui `compliance:view`); zápisy vyžadují `ROLE_OPERATOR`/`ROLE_ADMIN`/`ROLE_API`.

## Endpointy

| Metoda | Cesta | Role | Shrnutí |
|---|---|---|---|
| `POST` | `/api/v1/disputes` | OPERATOR/ADMIN/SERVICE | Otevřít novou reklamaci → `201` |
| `GET` | `/api/v1/disputes?status=` | jakákoli role | Seznam reklamací dle stavu (výchozí `OPEN`) |
| `GET` | `/api/v1/disputes/{id}` | jakákoli role | Získat reklamaci dle ID → `200` / `404` |
| `PUT` | `/api/v1/disputes/{id}` | OPERATOR/ADMIN/SERVICE | Aktualizovat stav / řešení (`@Authorize dispute.update`) |
| `GET` | `/api/v1/disputes/reference/{ref}` | jakákoli role | Získat reklamaci dle reference → `200` / `404` |
| `GET` | `/api/v1/disputes/account/{accountId}` | jakákoli role | Seznam reklamací pro účet |
| `POST` | `/api/v1/disputes/{id}/evidence` | OPERATOR/ADMIN/SERVICE | Přidat důkaz → `201` |
| `GET` | `/api/v1/disputes/{id}/evidence` | jakákoli role | Seznam důkazů |
| `POST` | `/api/v1/disputes/{id}/withdraw` | OPERATOR/ADMIN/SERVICE | Stáhnout reklamaci |
| `POST` | `/api/v1/disputes/{id}/escalate` | OPERATOR/ADMIN/SERVICE | Eskalovat reklamaci |
| `POST` | `/api/v1/disputes/{id}/refund/approve` | OPERATOR/ADMIN | Schválit vrácení, o kterém rozhodla jiná osoba |
| `POST` | `/api/v1/disputes/{id}/refund/correct` | OPERATOR/ADMIN | Opravit reklamovanou částku a měnu na téže reklamaci |
| `POST` | `/api/v1/disputes/{id}/refund/manual-payment` | OPERATOR/ADMIN | Zaznamenat vrácení zaplacené pracovníkem |
| `POST` | `/api/v1/disputes/{id}/refund/manual-payment/confirm` | OPERATOR/ADMIN | Potvrdit ruční vrácení, které zaznamenala jiná osoba |
| `GET` | `/api/v1/disputes/{id}/timeline` | jakákoli role | Získat časovou osu reklamace |
| `GET` | `/api/v1/disputes/{id}/evidence/verify` | OPERATOR/ADMIN/API | Ověřit řetězec hashů důkazů chránící proti manipulaci |

## Ověření řetězce důkazů

Každý záznam důkazu nese `prevHash` a `recordHash`. Nové záznamy dostávají `hashVersion = 3`; hash zahrnuje verzi (jako první pole), ID důkazu a `submittedAt` s mikrosekundovou přesností, takže verzi ani ID nelze změnit, aniž by se rozbil vlastní hash záznamu.

Záznamy vzniklé před zavedením `hash_version` (migrace V12) mají `hashVersion = null` a jsou **legacy**: jejich podoba hashe obsahovala hodnoty, které Postgres nezachová beze změny, proto jejich obsah nelze přepočítat. Nikdy se nepřehashovávají.

`GET …/evidence/verify` vrací `EvidenceChainVerification`:

- `itemsChecked` — verzované záznamy, jejichž obsah byl plně přepočten.
- `legacyItems` — legacy záznamy, které jsou započteny, ale nepřepočítávají se.
- `intact` — návaznost celého řetězce (každý `prevHash` se rovná uloženému `recordHash` předchozího záznamu, včetně legacy záznamů) a obsah všech verzovaných záznamů.

Legacy záznamy smějí tvořit pouze počáteční část řetězce; legacy záznam za verzovaným je hlášen jako downgrade (porušení). Omezení: úpravu obsahu legacy záznamu, která ponechá uložený `recordHash`, nelze odhalit, a reklamace, jejíž celý řetězec je legacy, vrací `itemsChecked=0, legacyItems=N` — než budete `intact=true` považovat za důkaz, zkontrolujte `legacyItems`.

## Požadavek — otevřít reklamaci

`POST /api/v1/disputes` (tělo, dle Kotlin DTO):

```json
{
  "transactionId": "uuid",
  "accountId": "uuid",
  "partyId": "uuid",
  "disputeType": "UNAUTHORIZED",
  "amount": 129.90,
  "currency": "EUR",
  "description": "Card not present, not me",
  "merchantName": "ACME GmbH",
  "merchantId": "MID-123",
  "transactionDate": "2026-05-30"
}
```

`disputeType` ∈ `UNAUTHORIZED | DUPLICATE | GOODS_NOT_RECEIVED | NOT_AS_DESCRIBED | CREDIT_NOT_PROCESSED | TECHNICAL_ERROR | OTHER`. Server přiřadí `reference`, nastaví `status=OPEN`, `resolution=PENDING` a `resolutionDeadline = dnes + 45 dní`.

## Požadavek — aktualizace

`PUT /api/v1/disputes/{id}` — všechna pole volitelná:

```json
{ "status": "RESOLVED_CUSTOMER", "resolution": "CHARGEBACK", "chargebackAmount": 129.90, "resolvedBy": "operator-42" }
```

Částka v požadavku je kladná, nejvýše se 16 číslicemi před desetinnou čárkou a 4 za ní. Cokoli jiného je `400`, u `.../refund/correct` je to `422`.

`status` ∈ `OPEN | UNDER_REVIEW | PENDING_CUSTOMER | PENDING_MERCHANT | RESOLVED_CUSTOMER | RESOLVED_MERCHANT | WITHDRAWN | ESCALATED`. Dosažení `RESOLVED_*` nebo `WITHDRAWN` orazítkuje `resolvedAt`.

## Vrácení neautorizované platby

Reklamace typu `UNAUTHORIZED` nese objekt `refund` se zákonnou lhůtou: konec pracovního dne následujícího po oznámení (směrnice 2015/2366, čl. 73).

1. `POST /api/v1/disputes/{id}/resolve` s výsledkem `UPHELD` nebo `PARTIAL` ji převede do `AWAITING_APPROVAL`.
2. `POST /api/v1/disputes/{id}/refund/approve` provede přihlášená osoba, která o vrácení nerozhodla ani je neopravila, a pošle `refund.revision`, kterou kontrolovala. Stav se změní na `REQUESTED` a transaction-service dostane pokyn vrácení zaúčtovat.
3. Výsledek se vrátí jako `POSTED`, `REFUSED` nebo `MANUAL_DUE`. U `MANUAL_DUE` zaplatí zákazníkovi pracovník a zaznamená to přes `POST /api/v1/disputes/{id}/refund/manual-payment`; jiná osoba to potvrdí přes `.../manual-payment/confirm` s revizí. Pokud se od té revize něco změnilo, obě volání vrátí `409`.

Odmítnutý nárok (`REFUSED`) se špatnou částkou nebo měnou se opraví přes `POST /api/v1/disputes/{id}/refund/correct` na téže reklamaci, takže lhůta dál běží od prvního oznámení. Oprava je nové rozhodnutí a vrací se do kroku 2.

Reklamace typu `UNAUTHORIZED` otevřená dřív, než vracení existovalo, dostane stejný objekt se lhůtou od původního data oznámení. Pokud byl nárok už uznán, je vrácení ve stavu `REFUSED` s důvodem `DECIDED_BEFORE_REFUNDS`, dokud o něm pracovníci nerozhodnou znovu.

`POST /api/v1/disputes` a `GET /api/v1/disputes/account/{accountId}` vracejí zákaznický pohled: bez jmen pracovníků, bez interních důvodů a u vrácení jen `IN_PROGRESS`, `PAID` nebo `NOT_DUE`. Ostatní čtení jsou pro pracovníky.

Znovuotevření, eskalace nebo rozhodnutí ve prospěch obchodníka před krokem 2 ruší předchozí rozhodnutí. Po kroku 2 už reklamaci nelze stáhnout ani změnit. `RESOLVED_CUSTOMER` nelze u tohoto typu nastavit přes `PUT`.

## Idempotence

`Idempotency-Key` je povolen konfigurací CORS, ale služba zatím **nevynucuje** idempotentní opakování u mutací (v `DisputeResource` není zapojen idempotency store). `open` vytváří referenci založenou na čase (`DSP-<epochMillis>`); opakovaný `POST` vytvoří novou reklamaci. Zpevnění idempotence je sledovaný follow-up (TBD).

## Chybový model

Chyby používají schéma `ApiError` `{ "code": "...", "message": "..." }` pro `404`. Pozor: resource aktuálně mapuje neočekávaná selhání u `open`/`update` na `500` s tělem `{ "error": "<message>" }` namísto strukturovaného `ApiError`; `GET /{id}` vrací `404` (prázdné), když nenalezeno. Sjednocení chybových odpovědí na jednu obálku je follow-up (TBD).

## Verzování

- URL major: `/api/v1` (== `openbank.api.version`).
- Verze API kontraktu: `openapi.yaml:info.version` = `1.0.0` — nezávislá na release verzi (`version.txt` / `quarkus.application.version`, ADR-0048).
- Hlavičky `X-API-Version` / `X-Service-Version` a `/api/v1/info` poskytuje `openbank-libs`.
