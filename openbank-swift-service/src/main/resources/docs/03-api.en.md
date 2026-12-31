# API

REST contract from `src/main/resources/openapi.yaml` (`OpenAPI 3.1.0`, `info.version 1.0.0`). The URL major matches `openbank.api.version = 1` → all paths are under `/api/v1` (API contract axis is independent of the release `version.txt`, per [ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).

Base URL (local dev): `http://localhost:8122`. JSON in/out (`application/json`).

## Endpoints

| Method | Path | Operation | Purpose |
|---|---|---|---|
| `POST` | `/api/v1/swift` | `sendSwiftMessage` | Submit a SWIFT message for dispatch (idempotent) |
| `GET` | `/api/v1/swift/{id}` | `getSwiftMessage` | Get a message by UUID |
| `GET` | `/api/v1/swift/status/{status}` | `listSwiftByStatus` | List messages by lifecycle status |
| `POST` | `/api/v1/swift/{id}/ack` | `acknowledgeSwiftMessage` | Record ACK from receiving bank → `ACKNOWLEDGED` |
| `POST` | `/api/v1/swift/{id}/reject` | `rejectSwiftMessage` | Record rejection → `REJECTED` |
| `POST` | `/api/v1/swift/{id}/dispatch-resolutions` | `proposeDispatchResolution` | Record what the scheme answered about a held MT103 |
| `GET` | `/api/v1/swift/{id}/dispatch-resolutions` | `listDispatchResolutions` | List the recorded answers |
| `PATCH` | `/api/v1/swift/{id}/dispatch-resolutions/{resolutionId}` | `decideDispatchResolution` | Approve or decline as a second person |
| `GET` | `/api/v1/swift/messages` | (resource only) | List all messages — **present in `SwiftResource` but not in `openapi.yaml`** (contract drift, see note) |

> **Contract drift to reconcile:** `SwiftResource.listAll()` exposes `GET /api/v1/swift/messages`, which is not described in `openapi.yaml`. The OpenAPI file should be updated to add it (or the endpoint removed) so the contract test stays green. Flagged as TBD.

A message response includes `schemeDispatchedAt`. When it is set and the status is still `VALIDATED`, the MT103 may already have been sent to the scheme and is held rather than submitted again.

## Submit — `POST /api/v1/swift`

Request body `SendSwiftCommand` (required fields): `idempotencyKey`, `messageType`, `senderBic`, `receiverBic`, `transactionReference`, `valueDate`, `currency`, `amountMinorUnits`, `beneficiaryAccount`, `beneficiaryName`. Optional: `relatedReference`, `orderingCustomerAccount`, `orderingCustomerName`, `remittanceInfo`, `chargeCode` (default `SHA`), `priority` (default `NORMAL`).

Field constraints (from the schema): BIC matches `^[A-Z]{4}[A-Z]{2}[A-Z0-9]{2}([A-Z0-9]{3})?$` (8 or 11 chars); `transactionReference` ≤ 16 (SWIFT field 20); `relatedReference` ≤ 16 (field 21); `valueDate` is `^\d{8}$` (YYYYMMDD); `currency` is ISO 4217 `^[A-Z]{3}$`; `amountMinorUnits` ≥ 1; `remittanceInfo` ≤ 140 (field 70); `chargeCode` ∈ {OUR, SHA, BEN} (field 71A).

Example (MT103 customer credit transfer):

```json
{
  "idempotencyKey": "pay-2024-001",
  "messageType": "MT103",
  "senderBic": "KOMBCZPP",
  "receiverBic": "DEUTDEDB",
  "transactionReference": "TXN20240101001",
  "valueDate": "20240101",
  "currency": "EUR",
  "amountMinorUnits": 150000,
  "orderingCustomerAccount": "CZ6508000000192000145399",
  "orderingCustomerName": "Jan Novák",
  "beneficiaryAccount": "DE89370400440532013000",
  "beneficiaryName": "Hans Müller",
  "remittanceInfo": "Invoice INV-2024-001",
  "chargeCode": "SHA",
  "priority": "NORMAL"
}
```

Responses:

| Code | Meaning |
|---|---|
| `201` | Accepted and queued; returns the `SwiftMessage` (status `VALIDATED`) |
| `400` | Invalid request body; for amount/currency see [Amount and currency](#amount-and-currency) |
| `409` | Duplicate idempotency key with conflicting payload (`ProblemDetail`) |
| `422` | BIC validation failed or business-rule violation (`ProblemDetail`) |

## Amount and currency

`amountMinorUnits` + `currency` are built into a kernel `Money` (`Money.parseInbound`, #11604) in
`SwiftResource` **before** the idempotency lookup. SWIFT is cross-border, so there is no currency
allow-list: any ISO 4217 currency with a minor unit is accepted, and `amountMinorUnits` is read in
**that currency's** minor unit — JPY has 0 decimals (`1000` = 1000 yen), EUR 2 (`150000` = 1500.00),
KWD/BHD 3 (`1500` = 1.500). The same `Money` drives the pacs.008 `IntrBkSttlmAmt`, the
transaction-service settlement amount, the `swift.message.status-changed` event `amount` and the
`/messages` list `amount`; before #11604 all four shifted every currency by a fixed two places.

**Settlement booking and the value date.** After the scheme confirms ACSC, the MT103 settlement debit is
booked in transaction-service through its generated, typed client. `valueDate` is held and exposed here as
MT103 basic ISO (`YYYYMMDD`), while transaction-service parses ISO-8601 (`YYYY-MM-DD`), so the adapter
converts it before sending; previously the raw `YYYYMMDD` went on the wire and the booking could not be
accepted. A stored value that no longer parses sends nothing and the message stays `SENT`. Only HTTP
200/201/202 with a readable transaction whose status is `COMPLETED` prove settlement. A missing,
unreadable, `FAILED` or in-progress response remains uncertain, including a `204`. A `409` or
`400`/`422` does not complete the message. The caller retains `SENT` after an unavailable or uncertain
result; the settlement re-drive (#13686, see operations) retries it with the original
`swift-settlement-<messageId>` idempotency key, and any manual reconciliation must reuse that key too. The API contract
of this service (`valueDate` `^\d{8}$`) is unchanged.

| Input | Answer |
|---|---|
| `amountMinorUnits` not a whole number (`150.5`) | `400` `AMOUNT_SCALE_EXCEEDED`, field `amountMinorUnits` |
| `currency` not ISO 4217 with a minor unit (`XYZ`, `EURO`, `XAU`, empty) | `400` `CURRENCY_UNSUPPORTED`, field `currency` |
| `amountMinorUnits` beyond a signed 64-bit integer | `400` `VALIDATION_ERROR`, field `amountMinorUnits` |
| lower-case currency (`eur`) | accepted, stored as `EUR` |

The refusal is libs-runtime's problem document (`type`, `title`, `status`, `detail`, `code`,
`violations[]`); the rejected value is never echoed. Nothing is stored or published and the
`idempotencyKey` is not consumed — a corrected retry under the same key creates the message.

## Idempotency

Idempotency is **payload-level**, not header-level: the client supplies `idempotencyKey` in the `SendSwiftCommand`. `SwiftService.send` first calls `findByIdempotencyKey` and returns the existing message unchanged if found; the DB also enforces a `UNIQUE` constraint on `idempotency_key`. A repeated submit with the same key returns the original message without re-sending.

> Note: the platform `Idempotency-Key` HTTP header (allowed by CORS config) and the Redis client are wired into the service, but the send path keys off the body field.

## Acknowledge / Reject

- `POST /api/v1/swift/{id}/ack` — body `{ "ackRef": "ACKREF…" }`. Transitions a `SENT` message to `ACKNOWLEDGED` and sets `ackReceivedAt`; any other status answers 409. Only an MT103 that the scheme accepted becomes `SENT`, so other message types, and every message while scheme submission is off, cannot be acknowledged. Guarded by `@Authorize(action = "swift.acknowledge", resource = "#id")` (OPA, ADR-0034).
- `POST /api/v1/swift/{id}/reject` — body `{ "reason": "…" }`. Transitions to `REJECTED` and records `rejectionReason`.

Both return the updated `SwiftMessage`; `404` if the id is unknown; `409` if the message already has its result (only `VALIDATED` and `SENT` can be decided), changed since it was read, may already have been sent to the scheme (`VALIDATED` with `schemeDispatchedAt` set), or is being re-driven for settlement. Nothing is written then; read the message again.

### What the scheme answered — `/api/v1/swift/{id}/dispatch-resolutions`

An MT103 that is `VALIDATED` with `schemeDispatchedAt` set may have been sent. After 15 minutes an operator records the scheme's answer with `POST` (`answer` = `SENT`, `NOT_SENT` or `REFUSED`, `evidenceReference`, header `Idempotency-Key`). A different person decides with `PATCH …/{resolutionId}` (`approve`, `note`). The person who proposed gets 403, and so does the person who created the message, also under another account of theirs. Accounts are compared by the token claim `person_id`: an account without it can neither propose nor decide, the decider needs a second factor, and nobody can decide while the person who created the message is unknown (409 each). A machine is refused.

`SENT` and `NOT_SENT` both end in a booking, so both need `noManualBooking` = `true`. The service first searches the ordering account and answers 409 `ALREADY_DEBITED` when a debit since the creation of the message has the same amount or names the payment, and 409 `DEBIT_CHECK_UNAVAILABLE` when it cannot tell. The `ALREADY_DEBITED` answer lists the transactions. When one of them is another payment, the decider names it in `unrelatedDebits` (`transactionId` and `reason`, at most 20) and approves again; both are stored with the decision. A debit that carries the id of the message is never unrelated, and naming a transaction that was not found answers 409. A booking that is proven, waived or handled by hand answers 409 too.

- `SENT`: the message becomes `SENT` and the settlement re-drive books it once.
- `NOT_SENT`: the message goes through screening and the account check again and is submitted, or is rejected unsent when its value date is more than one business day old, by the calendar of its currency.
- `REFUSED`: the message is `REJECTED`.

## Status query — `GET /api/v1/swift/status/{status}`

`{status}` ∈ `PENDING | VALIDATED | SENT | ACKNOWLEDGED | REJECTED | FAILED`. Returns an array of `SwiftMessage`.

## Error model

Every error response is a `ProblemDetail` — the body libs-runtime renders. Five members are always present:

```json
{ "traceId": "…", "status": 404, "code": "NOT_FOUND", "message": "HTTP 404 Not Found", "timestamp": "2026-10-04T10:00:09Z" }
```

A typed refusal (ADR-0326, e.g. the amount/currency codes above) adds the RFC 9457 members `type`, `title`, `detail`, `instance`, plus `correlationId`, `retryable`, `violations[]` (`field`, `message`, `code`) and `details[]`. Branch on `code`, never on the text. The rejected value is never echoed. A 403 from the role check has an empty body; only an OPA policy deny carries one.

There is no `error` member: earlier revisions of the spec documented `ErrorResponse { error, message }` and `ValidationError`, which the service never sent (#11972). `SwiftErrorBodySpecConformanceIT` validates real responses against the published schema.

## Versioning

- **URL major** `/api/v1` ← `openbank.api.version`.
- **API contract version** `openapi.yaml: info.version = 1.0.0` — bumped from the OpenAPI diff (`oasdiff`), independent of the release `version.txt` ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).
- `X-API-Version` / `X-Service-Version` headers and `/api/v1/info` are served by `openbank-libs`.

## Management / supporting endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/docs` (Swagger UI) | 8122 | `always-include: true` |
| `/q/openapi` | 8085 | OpenAPI document |
| `/q/openbank/docs` | 8085 | Docs-as-Service (this documentation) |
| `/q/health` | 8085 | SmallRye Health (liveness/readiness) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |
