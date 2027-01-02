# API

The REST contract is defined in [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1, `info.version` 1.21.0) and served from the `TransactionResource`. All paths are under `/api/v1` (`openbank.api.version = 1`, ADR-0048). `X-API-Version` / `X-Service-Version` and `/api/v1/info` are served by `openbank-libs`.

> Note: the `openapi.yaml` `servers` entry lists port 8101 for local dev, but the running application binds **8102** (`application.yaml`). The POST initiate endpoint is implemented in `TransactionResource` but is not yet enumerated in `openapi.yaml` — treat the contract for `POST /api/v1/transactions` as documented here until the spec is regenerated (TBD).

## Endpoints

| Method | Path | Auth (roles) | Purpose |
|---|---|---|---|
| `GET` | `/api/v1/transactions?accountId&limit&cursor` | SERVICE, VIEWER, OPERATOR, ADMIN | List an account's transactions, cursor-paginated |
| `GET` | `/api/v1/transactions/search` | SERVICE, VIEWER, OPERATOR, ADMIN | BIAN-aligned search (IBAN/BBAN/reference/counterparty/amount/date/…) |
| `GET` | `/api/v1/transactions/{transactionId}` | SERVICE, VIEWER, OPERATOR, ADMIN | Get one transaction by id |
| `POST` | `/api/v1/transactions` | OPERATOR | Initiate a transaction (drives the payment saga) |
| `POST` | `/api/v1/transactions/record-only` | API (interest, billing and factoring identities only) | Record a COMPLETED transaction for a journal already posted to the ledger (ADR-0392); posts nothing |

All reads are authenticated — there is **no `@PermitAll` endpoint** (K7 / ADR-0018): transaction history is customer financial data and the search endpoint queries by IBAN/amount/counterparty, so it is gated to service callers plus viewers/operators/admins. Enforcement is locked by `TransactionSecurityContractTest`.

## Record-only — `POST /api/v1/transactions/record-only` (ADR-0392)

For services that post a customer-pocket journal themselves (interest capitalization, billing
fees, factoring advances and collections) so that the posting becomes a statement entry (ADR-0035). It **never posts**: it reads the
journal back from ledger-service by `journalId` and writes one COMPLETED row whose id is the
journal's `transactionId`.

- Caller: OPA action `transaction.record`, granted only to `service-account-openbank-interest`,
  `-billing` and `-factoring` (settlement is deferred to #17837: its one journal carries two customer pockets
  under one transactionId and needs a per-leg id scheme first). The producer is derived from the verified client id; any other client is 403.
- Body: `transactionId` (the journal's producer-minted id; no format required),
  `journalId`, `accountId` (the pocket), `side` (`DEBIT`/`CREDIT` of the pocket line), `amount`
  and `currencyCode` (the line's own currency, not `baseAmount`), `type` bound per producer (interest `INTEREST`; billing `FEE`, `REVERSAL` for a fee
  reversal; factoring `CREDIT`, `DEBIT`; anything else is 422 `RECORD_ONLY_TYPE_NOT_ALLOWED`),
  `description` (customer-facing, from the producer).
- Verified: journal `POSTED`, posted by this producer (ledger API 1.36.0 `origin.submitter` must be
  `service-account-openbank-<producer>`; another submitter is always 422 `RECORD_ONLY_JOURNAL_NOT_OWNED`;
  no origin is accepted and counted as `journal_origin_missing` while
  `openbank.transaction.record-only.require-journal-origin` is false (default), and is 422 once it is true),
  for factoring always with an origin (no grace, whatever the flag) and marked synthetic by the Ledger
  (a real journal is 422 `RECORD_ONLY_LEDGER_MISMATCH`), and only for the (account, type) pairs in
  `openbank.transaction.record-only.factoring-bindings` with `type` equal to `side` (else 422 `RECORD_ONLY_TYPE_NOT_ALLOWED`; while none is configured, or one is malformed, every new factoring record is a retryable 503 `SERVICE_UNAVAILABLE`),
  same `journalId` and `transactionId`, and a line with that `subAccountId`, `side`,
  `amount` and `currencyCode`. Booking and value date are the journal's.
- The verified Ledger journal supplies the synthetic classification. The transaction row and its
  completed outbox event retain that classification. An exact replay preserves the stored value.
  Confirm that every serving Ledger replica returns an explicit `synthetic` boolean before
  rollout. A missing or null value returns retryable 503 and creates no transaction or outbox row.
- Idempotency key is the composite (producer, `transactionId`) — `record-only:<producer>:<id>` — and
  the id is additionally claimed across producers (V26 `record_only_transaction_ids`). A `producer`
  field in the body is ignored.
- `201` recorded; `200` identical replay by the same producer (the ledger is not read again);
  `409` another producer or different facts; `422` the journal contradicts the request;
  `503` + `Retry-After` journal not found, still PENDING, or ledger unavailable. 409/422 are
  terminal, 503 is retryable. The body is the shared typed error (ADR-0326) with `code`
  `RECORD_ONLY_<REASON>` and `retryable`.
- Open vocabularies: `producer` in the response and `code` in the error body may gain values without a
  new API major. A client must accept a `producer` it does not know. For a `code` it does not know, it
  decides by the HTTP status and `retryable`.
- Producer convention (ADR-0392, gate `pocket-posting-record-only`): each producer module declares its OWN MicroProfile REST client interface named exactly `RecordOnlyTransactionClient` in its `src/main` and calls it from another file there; there is deliberately no shared client in openbank-libs.
- Emits `openbank.transactions.transaction.completed` only — never `initiated`, which fraud
  velocity and AML read as a customer initiation.

## List — `GET /api/v1/transactions`

Query params: `accountId` (uuid, required), `limit` (default 20, **at least 1**, otherwise `400`; above 200 it is served as 200), `cursor` (opaque, base64-encoded last id).

Response `200` — `TransactionPage`:

```json
{
  "data": [ { "...": "TransactionResponse" } ],
  "pagination": { "limit": 20, "hasNextPage": true, "nextCursor": "…", "previousCursor": null, "totalCount": null }
}
```

Cursor pagination uses `libs.api.pagination.CursorEncoder`; the service fetches `limit + 1` rows to compute `hasNextPage` and emits `nextCursor` only when more pages exist. The order is `initiatedAt` descending, then the id descending, and a page starts behind the cursor's transaction, so a transaction booked between two requests neither repeats nor hides a row. The cursor must name a transaction of the same `accountId`; any other or malformed cursor is a `400`. The spec still declares `hasMore` only because removing a published response property is breaking (oasdiff); the server has never sent it.

## Search — `GET /api/v1/transactions/search`

Optional filters: `accountId`, `iban`, `bban`, `referenceNumber`, `endToEndId`, `counterparty`, `status` (`PENDING|COMPLETED|REVERSED|FAILED`), `type` (`CREDIT|DEBIT|REVERSAL|FEE`), `dateFrom`, `dateTo` (ISO date), `amountMin`, `amountMax`, `channel`, `limit` (default 50, **coerced to 1..200**), `offset` (default 0, coerced ≥ 0).

Results are ordered by `initiatedAt` descending, then `id` descending, so transactions with the same time keep their place between two `offset` pages.

Response `200` — `TransactionSearchResult`:

```json
{ "data": [ … ], "count": 12, "limit": 50, "offset": 0 }
```

Unparseable `status`/`type` values are ignored (treated as no filter) rather than rejected.

Results are ordered newest first by initiation time, then by id, so rows of the same instant keep one place while a caller pages with `offset`.

## Get — `GET /api/v1/transactions/{transactionId}`

Response `200` — `TransactionResponse`; `404` (`ApiError`) when not found (mapped from `TransactionNotFoundException`).

## Initiate — `POST /api/v1/transactions`

Request body (`InitiateTransactionRequest`):

```json
{
  "idempotencyKey": "string (required)",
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

On success → `201 Created` with `Location: /api/v1/transactions/{id}` and a `TransactionResponse` body. The call runs the payment saga synchronously, so the returned `status` is already terminal (`COMPLETED` or `FAILED`).

A booking that names a `targetAccountId` credits that account. Before anything is persisted, transaction-service reads the account's published standing. The decision follows that standing (#19363): `ACTIVE` and `DORMANT` may be credited; `CLOSED`, `FROZEN` and `PENDING_ACTIVATION` may not. A restriction that sets `mayCredit` false is refused the same way. The refusal is `422` `TARGET_ACCOUNT_NOT_CREDITABLE` and nothing is booked. If standing cannot be read, the answer is `503` and the caller may retry. An identical replay of a booking that already exists is returned without asking standing again.

A reverse credits the original source account. That refund standing is read before the original is marked `REVERSED`. A known `mayCredit: false` answers `422` and the original stays `COMPLETED`. A non-branch reverse answers `503` when that standing cannot be read. A branch reverse keeps the committed route when standing cannot be read, and still refuses a refund account whose standing is known to deny the credit.

Incoming external credits are not taken in by this service today. A future intake must return the payment rather than retry a `422`.

### TransactionResponse

| Field | Type | Notes |
|---|---|---|
| `id` | uuid | |
| `referenceNumber` | string | generated `TXN<epochMillis><rand>` |
| `type` | string | TransactionType |
| `sourceAccountId` / `targetAccountId` | uuid? | |
| `amount` | number | |
| `currencyCode` | string | ISO 4217 |
| `status` | string | TransactionStatus |
| `description` | string? | |
| `valueDate` / `bookingDate` | date | resolved by `SettlementDateResolver` |
| `initiatedAt` / `completedAt` | date-time | `completedAt` null until terminal |

## Idempotency

- The caller supplies `idempotencyKey` in the initiate request. A replay returns the **existing** transaction (`findByIdempotencyKey`) — no duplicate booking.
- A replay must repeat the type, accounts, amount, currency, initiating party and settlement currency. When a cross-currency request fixes the settlement amount, that amount is compared instead of the payment amount. A key already bound to a different request answers `409` (`IDEMPOTENCY_KEY_REUSED`).
- Enforced at the DB by `uq_transactions_idempotency (idempotency_key, booking_date)` and `uq_payment_sagas_idempotency (idempotency_key)`.
- The downstream ledger post is itself idempotent (key `workflow-{id}-ledger` for an ordinary payment, `payment:{id}` for a branch payment).

## Error model

Errors follow the shared `openbank-libs` `CommonExceptionMappers`:

| Exception | HTTP | Body |
|---|---|---|
| `IllegalArgumentException` (malformed input) | `400` | `VALIDATION_ERROR` |
| `IllegalStateException` (broken invariant, e.g. non-positive amount) | `422` | `BUSINESS_RULE_VIOLATION` |
| `TransactionNotFoundException` | `404` | `{ "error": "…" }` (service-local mapper) |
| `FxRateUnavailableException` | propagated → 5xx | no FX rate for cross-currency settlement |
| any other `Exception` | `500` | correlation-aware `GenericExceptionMapper` |

## Reverse — `POST /api/v1/transactions/{transactionId}/reverse`

Outside branch mode a reversal credits the original payer and does not debit a payee. A completed booking that has both a source and a target account is therefore refused with 422, and the original stays `COMPLETED`. A completed booking with no target account, such as a rail debit whose payee is outside the bank, still reverses. Branch reversals keep their own path and debit the payee.

Domain invariants that must surface as 422 deliberately throw `IllegalStateException` (`check(...)`), never `IllegalArgumentException`, to route through the shared mapper without colliding with a service-local one (ADR-0049 D4).

## Versioning

- **API contract axis:** `openapi.yaml:info.version` (1.21.0); its major == URL `/api/v{N}` == `openbank.api.version` (1). An API change classifies its own bump from the OpenAPI diff (ADR-0048).
- **Release axis:** `version.txt` (1.2.1), owned by release-please — independent of the API axis.

## Same-account currency exchange

Transaction search returns optional `exchangeLegs` for transfers between two currency pockets of the same account. The sell leg has direction `DBIT` and uses the booked base amount and currency. The buy leg has direction `CRDT` and uses the booked transaction amount and currency. The top-level `amount` and `currencyCode` continue to describe the buy leg.
