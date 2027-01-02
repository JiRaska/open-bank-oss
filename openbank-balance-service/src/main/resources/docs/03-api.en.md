# API & contracts

## Base

- **Production base:** `http://openbank-balance-service:8103/api/v1`
- **OpenAPI:** [`/q/openapi`](http://localhost:8103/q/openapi)

## Authentication

Bearer token (Keycloak realm `openbank`):

| Role | Rights |
|---|---|
| `ROLE_VIEWER` | GET only |
| `ROLE_OPERATOR` | GET + holds + capture + release |
| `ROLE_COMPLIANCE` | + set arranged overdraft |
| `ROLE_SERVICE_*` | service-to-service calls (transaction-service, card-issuance-service) |

## Endpoints

### Read balance

```http
GET /api/v1/balances/{accountId}
```

```http
200 OK
{
  "balances": [
    {
      "id": "5f0c2f0e-6a0e-4b52-9c1c-0d7f3e2a1b00",
      "accountId": "7f3e2a1b-1111-4222-8333-444455556666",
      "currency": "EUR",
      "bookedAmount": 1234.56,
      "availableAmount": 1184.56,
      "reservedAmount": 50.00,
      "pendingAmount": 0.00,
      "updatedAt": "2026-05-30T14:23:01Z",
      "version": 47,
      "arrangedOverdraftLimit": 1000.00,
      "notYetEffectiveCredit": 0.00,
      "effectiveAvailableAmount": 1184.56,
      "isOverdrawn": false
    }
  ]
}
```

### Ledger postings behind a pocket (diagnostic)

```http
GET /api/v1/balances/{accountId}/{currency}/movements?from=2026-11-01&to=2026-11-30&limit=1000&offset=0
```

Lists the dated ledger postings (signed `delta`, `entryDate`, `journalEntryId`, `transactionId`) of one pocket. It is not a statement entry source: statement entries stay on transaction-service (ADR-0035). The only machine consumer is statement-service's postings-without-a-transaction check (#17802).
- OPA action `balance.movements.read` is granted only to `service-account-openbank-statement` and to human operators/admins. Every other machine identity is vetoed.
- A request carrying `X-Customer-Party-Id` answers 404.
- `to` must be before the current accounting day. Otherwise the answer is 400, because offset paging over a still-moving day can skip or repeat a row.

A pocket with no balance row yet answers the balance read with `404` and `code: BALANCE_ROW_ABSENT`, which is a stable contract. Any other 404 carries no such code.

### Initialise a pocket

```http
POST /api/v1/balances/{accountId}/initialize
{ "currency": "EUR" }
```

Opens an empty pocket only. `initialAmount` and `arrangedOverdraftLimit` must be zero or omitted, for every caller; otherwise the answer is 400. Booked funds arrive through movements, and the arranged overdraft limit has its own operation.

### Create hold

```http
POST /api/v1/balances/{accountId}/holds
Idempotency-Key: <uuid>

{
  "currency": "EUR",
  "amount": "50.00",
  "reason": "CARD_AUTHORIZATION",
  "referenceId": "auth-2026-05-30-1234",
  "expiresAt": "2026-05-30T20:00:00Z"
}
```

```http
201 Created
{
  "holdId": "hold-…",
  "balance": { …snapshot after the hold… }
}
```

**Reasons:** `CARD_AUTHORIZATION`, `PAYMENT_RESERVE`, `MANUAL_HOLD`, `COMPLIANCE_HOLD`.

### Capture hold

```http
POST /api/v1/balances/holds/{holdId}/capture
Idempotency-Key: <uuid>

{ "actualAmount": "47.30" }   // may be ≤ the original hold
```

### Release hold

```http
DELETE /api/v1/balances/holds/{holdId}
```

### Set arranged overdraft

```http
PATCH /api/v1/balances/{accountId}/overdraft
{ "currency": "EUR", "arrangedOverdraftLimit": "2000.00" }
```

## Amount and currency at the boundary (#11604)

Every money-carrying input is built into a kernel `Money` (`Money.parseInbound`) before anything
else happens — before the hold's `(accountId, currency, referenceId)` replay lookup (ADR-0287), the
credit/debit `referenceId` movement marker (V8), any write, and any outbox event. Applies to
`POST /holds`, `/credit`, `/debit` (`amount` + `currency`), `/initialize` (`initialAmount`,
`arrangedOverdraftLimit` + `currency`) and `PUT /{currency}/overdraft-limit` (`arrangedOverdraftLimit`).

| Input | Answer |
|---|---|
| more decimals than the currency allows (`10.005 EUR`, `1000.5 JPY`, `1.2345 KWD`) | 400 `AMOUNT_SCALE_EXCEEDED` |
| not an ISO 4217 code with a minor unit (`XYZ`, `EURO`, `XAU`, blank) | 400 `CURRENCY_UNSUPPORTED` |
| absent amount/currency, more than 19 integer digits | 400 `VALIDATION_ERROR` |
| hold/credit/debit `amount` of zero or less; negative overdraft limit | 400 `VALIDATION_ERROR` |
| a non-zero `initialAmount` or `arrangedOverdraftLimit` on `/initialize` | 400 `VALIDATION_ERROR` |
| first credit application when account standing publishes `mayCredit: false` | 422 `ACCOUNT_NOT_CREDITABLE` |
| first credit application when account standing cannot be read | 503 `ACCOUNT_STANDING_UNAVAILABLE` |

A direct credit reads the account standing published by account-service. `ACTIVE` and `DORMANT`
may be credited. `CLOSED`, `FROZEN` and `PENDING_ACTIVATION` are refused, because that standing
already publishes `mayCredit: false`. A replay of a `referenceId` that already landed returns the
stored balance even if the account can no longer be credited. A settlement debit reversal
`settlement-debit-reversal-<id>` of the same amount and currency restores `settlement-debit-<id>`
after that debit landed, so a later standing refusal cannot leave the payer debited. A reversal
whose debit never landed, or whose amount differs, still follows the standing check. The shared
error mapper returns those refusals with the stable `code` values above.

The body is the platform RFC 9457 `ProblemDetail`; `violations[].field` names the field and the
rejected value is never echoed. Nothing is reserved, booked or announced and the `referenceId`
stays free, so a corrected retry applies. Never rounded: trailing zeros are fine (`10.5000 EUR` is
`10.50`), case and blanks in the currency are ignored (`eur` is `EUR`).

Valid input stores the same `NUMERIC(19,4)` value as before. The hold response and the
`HOLD_PLACED` / `BALANCE_UPDATED` event `amount` now carry the currency scale (`10.50` for a
request of `10.5`, `250.00` for `250`); balance reads still come from the `NUMERIC(19,4)` columns
unchanged, and no read path builds `Money`, so stored rows cannot fail to load.

**Kafka consumers.** `ledger-events-in` builds the `AccountBookedChanged` `delta` as `Money`;
`balance-init-in` builds the `AccountCreated` currency as a kernel `CurrencyCode`. A refusal is
rethrown, so the channel's `failure-strategy: dead-letter-queue` parks the record on
`openbank.dlq.balance.ledger-events-in` / `openbank.dlq.balance.balance-init-in` (with the original
String payload) and the channel continues — no dedup marker, pocket, balance change or event is
written. Zero and negative deltas remain valid (they are posted ledger facts).

## Error model (unified `openbank-libs.api.ApiError`)

| HTTP | code | When |
|---|---|---|
| 400 | `AMOUNT_SCALE_EXCEEDED` / `CURRENCY_UNSUPPORTED` / `VALIDATION_ERROR` | amount + currency are not a kernel `Money`, or a non-positive movement (see above) |
| 404 | `balance-not-found` | `(accountId,currency)` does not exist |
| 404 | `hold-not-found` | holdId does not exist |
| 409 | `idempotency-key-mismatch` | replay with a different body |
| 409 | `optimistic-lock-conflict` | concurrent update, client should retry |
| 422 | `insufficient-funds` | debit exceeded `available + arranged_overdraft` |
| 422 | `hold-already-captured` | cannot capture twice |
| 500 | `internal-error` | with correlationId |

## Events (`openbank.balance.events`)

| Event | Trigger | Key fields |
|---|---|---|
| `BALANCE_UPDATED` | credit/debit, ledger projection or value-date roll | eventId, accountId, currency, bookedAmount, availableAmount, reservedAmount, occurredAt |
| `HOLD_PLACED` | hold creation | eventId, accountId, currency, amount, availableAmount, occurredAt |
| `HOLD_RELEASED` | hold release or ledger cover consumption | eventId, accountId, currency, amount, availableAmount, occurredAt |

`balance.low.v1` is planned in ADR-0333 and is not emitted. Account-level opt-in, a downward
threshold crossing, cooldown and ownership checks must exist before it becomes a customer intent.

## Backward compatibility

- API `/api/v1/...`. v2 runs in parallel for 6 months.
- Event version in topic name + per-event `v1` suffix in the type.
- OpenAPI diff in CI prevents breaking changes without a bump.

## Read active holds

`GET /api/v1/balances/{accountId}/holds` returns `{ "holds": [...] }`, or an empty array.
Each row exposes its id, accountId, amount, currency, reason, referenceId and lifecycle timestamps.
Only unreleased holds with no expiry or an expiry strictly after the service clock are returned.
This read does not release funds, update the balance or emit an event; excluding an expired row
is not evidence that the reservation has been released. Ordinary holds past `expires_at` are
released by `balance-ordinary-hold-expiry`, which restores the available amount. `POST .../holds`
answers 503 when the pocket lock is not taken within 2 seconds; nothing is reserved and the caller
may retry.

The endpoint uses the sibling reads' `ROLE_API`, `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`
role gate and `balance.read` OPA decision. When trusted customer-edge supplies
`X-Customer-Party-Id`, the account owner must match; missing accounts and mismatches return 404.
Omitting that header retains the existing service-reader path, not a customer ownership proof —
except for customer-edge's own verified service-account, which reads only for a customer: on all
three balance reads it gets 404 without the header (#17816).
No identity returns 401 and an unrelated role returns 403. Hold reasons and reference ids are
sensitive financial metadata; the assistant's `get_balance_holds` tool passes this response through.

## Low-balance alert setting

`GET` and `PUT /api/v1/balances/{accountId}/{currency}/low-balance-alert` read and set the customer's
alert threshold for one pocket. They are for customer-edge only: its service account holds
`ROLE_OPERATOR`, which staff hold as well, so the service checks the verified token client and the
policy rule `edge-owned-balance-alert` pins the same account. Every other caller gets 403.

customer-edge sends the customer in `X-Customer-Party-Id`. An account that party does not own returns
404, as does a `GET` when no setting is stored. Saving a setting does not move or reserve money. Alerts
are sent only when `openbank.balance.low-alerts-enabled` is on; it is off by default.
