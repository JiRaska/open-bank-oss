# API & contracts

The REST contract is formalized in [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1.0, `info.version: 1.1.0`). The URL major version (`/api/v1`) is the API-contract axis (ADR-0048) and is independent of the service release version (`version.txt`).

## Base path

- **In-cluster base:** `http://openbank-domestic-payment:8116/api/v1`
- **OpenAPI spec:** `/q/openapi`
- **Swagger UI:** `/api/docs` (`quarkus.swagger-ui.path`, always-included)

## Authentication

All endpoints require a **Keycloak Bearer token** (realm `openbank`, RS256 JWT). Per-endpoint roles:

| Endpoint | Roles allowed |
|---|---|
| `POST /domestic-payments` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |
| `GET /domestic-payments/{paymentId}` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |
| `GET /domestic-payments` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`, `ROLE_API` |
| `PATCH /domestic-payments/{paymentId}/status` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` + `@Authorize(action="domesticPayment.transitionStatus")` (OPA, ADR-0034) |

For payment creation, the role/OPA check is followed by an initiator-scope check (ADR-0335 D5). The pension client service account is recognized only from a verified JWT with a non-empty subject, `azp` matching that client, and `preferred_username` matching `service-account-<azp>`; it may debit only the configured pension account. The edge client service account also requires `ROLE_OPERATOR` for general scope. A staff token gets general scope only with an allowed staff role and verified interactive-user claims. A role alone, a username that merely looks like a service account, or an unknown machine client does not grant general payment creation.

OIDC is disabled only in `%dev` and `%test` profiles.

## Idempotence

`POST /domestic-payments` **requires** the header:

```
Idempotency-Key: <client-generated-unique-key>
```

Rules:
- A blank or longer-than-128-character key is rejected (`400`).
- Postgres atomically binds the key to a SHA-256 of the normalized command and authenticated actor scope, together with the payment and its outbox event.
- An exact replay returns the durable payment with `X-Idempotency-Replayed: true`; a changed request or unverifiable legacy row returns `409 IDEMPOTENCY_KEY_REUSED` (`application/problem+json`). Redis is not a create-payment authority. For an unverifiable legacy row, do not retry under a new key: the first attempt may have committed, so resolve it through payment-status lookup/operator reconciliation.

## Key endpoints

### Create a domestic payment

```http
POST /api/v1/domestic-payments
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b

{
  "debtorAccountId": "f0c1...-uuid",
  "debtorAccountNumber": "19-2000145399",
  "debtorBankCode": "0800",
  "debtorName": "Jan Novák",
  "creditorAccountNumber": "123456788",
  "creditorBankCode": "0100",
  "creditorName": "ČEZ a.s.",
  "amount": 1500.00,
  "currency": "CZK",
  "variableSymbol": "1234567890",
  "specificSymbol": null,
  "constantSymbol": "0308",
  "messageForPayee": "Invoice 2026-01",
  "priority": "STANDARD",
  "transferScope": "INTERNAL_CLIENT",
  "technicalAccountCode": null,
  "statementLabel": null,
  "endToEndId": null
}
```

```http
201 Created
Location: /api/v1/domestic-payments/{paymentId}
Content-Type: application/json

{
  "id": "…uuid…",
  "status": "VALIDATED",      // or RECEIVED (held for review / screening down) / REJECTED (sanctions hit)
  "debtorAccountId": "…",
  "creditorAccountNumber": "123456788",
  "creditorBankCode": "0100",
  "amount": 1500.00,
  "currency": "CZK",
  "endToEndId": "DOMS1716...",
  "rejectReason": null,
  "createdAt": "2026-06-09T10:42:13Z"
}
```

**Notes:**
- The returned `status` reflects the synchronous screening outcome (see [02 — Architecture](./02-architecture.md)): `VALIDATED` (clear), `RECEIVED` (held for review or screening unavailable), or `REJECTED` with `rejectReason=SANCTIONS_HIT`.
- `endToEndId` is generated if not supplied (`DOM<priority-initial><epoch-millis><rand>`).
- `transferScope=TECHNICAL_ACCOUNT` requires `technicalAccountCode`.
- Debtor and creditor accounts (`prefix-base` + 4-digit bank code) must be issuable Czech accounts: at most 6 prefix and 10 base digits, and both parts must pass the CNB mod-11 checksum (Decree 169/2011). Otherwise the request is a 400 `VALIDATION_ERROR` naming the field, before the `Idempotency-Key` is bound. The same rule applies to batch draft items and to the delegated create (#16748). The scheme adapter builds the IBAN as `CZ` + check digits + `bankCode(4)` + `prefix(6)` + `base(10)`. A stored payment whose account fails the rule is not transmitted: it ends `REJECTED` with `INVALID_ACCOUNT_NUMBER` (ISO reason `AC01`). An in-house payee whose published standing says `mayCredit: false` is not transmitted either: it ends `REJECTED` with `BENEFICIARY_ACCOUNT_CLOSED` (ISO reason `AC04`). That covers `CLOSED`, `FROZEN` and `PENDING_ACTIVATION`. A missing standing is not a refusal; settlement and transaction-service ask again (#19363).
- A `domestic.payment.created` outbox event is written in the same transaction; a `domestic.payment.status-changed` event follows if screening transitions the payment.

### Get a payment

```http
GET /api/v1/domestic-payments/{paymentId}
→ 200 (DomesticPaymentResponse) | 404 (ApiError NOT_FOUND)
```

### List payments

```http
GET /api/v1/domestic-payments?status=VALIDATED&debtorAccountId={uuid}&limit=50&offset=0
→ 200 [DomesticPaymentResponse]
```

`limit` is coerced into `1..200`; `offset` is coerced to `>= 0`.

### Transition status

```http
PATCH /api/v1/domestic-payments/{paymentId}/status
{
  "targetStatus": "SENT_TO_CLEARING",
  "rejectReason": null,          // required when targetStatus = REJECTED
  "rejectDetail": null
}
→ 200 (updated DomesticPaymentResponse) | 404 | 409 (illegal transition)
```

State machine (`DomesticPayment.canTransitionTo`):

```
RECEIVED         → VALIDATED | REJECTED | CANCELLED
VALIDATED        → SENT_TO_CLEARING | REJECTED | CANCELLED
SENT_TO_CLEARING → SETTLED | RETURNED | REJECTED
SETTLED / REJECTED / RETURNED / CANCELLED → (terminal)
```

`REJECTED` requires a `rejectReason` (e.g. `SANCTIONS_HIT`, `AML_HOLD`, `INSUFFICIENT_FUNDS`, `AMOUNT_LIMIT_EXCEEDED`, …). `submittedAt` is stamped on first non-`RECEIVED` transition; `settledAt` on `SETTLED`/`RETURNED`/`CANCELLED`.

An operator `REJECTED` or `CANCELLED` is refused with 409 while `scheme_dispatched_at` is set and the payment is not yet `SENT_TO_CLEARING`. The payment may already have been handed to the scheme, so the status stays as it was. The check runs under the same row lock as the dispatch claim. After the scheme accepts, `SENT_TO_CLEARING` to `REJECTED` stays the payee-unresolved recovery in runbook 0032.

### Company payment batch drafts

`/api/v1/business-payment-batches` stores draft-only aggregates for one company. The trusted
customer edge calls it with a service token plus `X-Customer-Party-Id`; writes also carry the
human `X-Actor-Party-Id`. This service rejects other callers. A draft has 1–100 CZK items,
server-computed item count and total minor units, a revision and timestamps. It has no submit
endpoint and cannot dispatch funds.

Creation requires `Idempotency-Key` and persists a canonical-body hash: an exact retry returns
200 with the original draft; a conflicting body returns 409. List pages contain at most 20
drafts. Detail pages contain at most 20 items. Replacing all items requires `If-Match` with the
current revision; a stale revision returns 409. The successful response structures are declared
in `openapi.yaml`.

## Error model

Errors use `openbank-libs` `ApiError` (`{ correlationId, status, code, message }`):

| HTTP | code | When |
|---|---|---|
| 400 | (validation) | missing `Idempotency-Key`, malformed body / enum |
| 400 | `AMOUNT_SCALE_EXCEEDED` / `CURRENCY_UNSUPPORTED` / `VALIDATION_ERROR` | `amount` + `currency` cannot be a kernel `Money` (more decimals than the currency allows, e.g. `100.005 CZK`; not an ISO 4217 code with a minor unit; absent or out of range), or the amount is zero or negative (#11604). Refused before the `Idempotency-Key` is looked up: nothing is persisted and a corrected retry under the same key succeeds |
| 400 | `CURRENCY_NOT_ALLOWED` | A valid currency other than CZK is refused on the Czech domestic rail (#12059), including technical-account transfers. The check runs before the `Idempotency-Key` is bound; nothing is persisted and a corrected CZK retry with the same key succeeds. `violations[]` names `currency` without echoing its value. |
| 401 | unauthorized | missing / invalid token |
| 403 | forbidden | role missing for the endpoint (or OPA deny in enforce mode) |
| 404 | `NOT_FOUND` | payment id does not exist (`DomesticPaymentNotFoundException`) |
| 409 | `CONFLICT` | illegal status transition (`InvalidDomesticPaymentStateTransitionException`) |

### Amount scale on reads (#11604)

The `amount` column stays `NUMERIC(20,6)`; the service reads it into a kernel `Money` at the
currency's minor-unit scale. Responses, the `domestic.payment.*` events and the payment confirmation
therefore carry `100.50` where they previously showed the column scale (`100.500000`) or the request's
own spelling (`100.5`). The values are numerically equal; only the text representation changes.

## Pension payment initiator identity (#12448)

The pension caller receives a scoped debtor account only when the authenticated JWT is a
service-account token for client `openbank-pension`: it has a subject, `azp` names that client,
and `preferred_username` matches `service-account-openbank-pension`. The JWT is verified by
Quarkus OIDC before this check. A matching principal name by itself cannot grant the scoped
capability. An invalid or missing configured debtor account permits no scoped payment. Existing
staff-role handling remains separate; ordinary `ROLE_API` callers do not receive this scope.

## Events

Topic: `openbank.domestic.payment.events` (Kafka, JSON, channel `events-out`).

| Event type | Trigger | Payload (key fields) |
|---|---|---|
| `domestic.payment.created` | `POST /domestic-payments` | paymentId, idempotencyKey, status, debtorAccountId, debtor/creditor account+bank, amount, currency, priority, endToEndId, occurredAt |
| `domestic.payment.status-changed` | any persisted transition | paymentId, previousStatus, newStatus, rejectReason, rejectDetail, occurredAt, settledAt (the persisted SETTLED transition time, null until settled; not the event creation time) |

Events are **append-only**; corrections are made by a new status-changed event, not by rewriting.

## Backward compatibility

- **API version in URL** (`/api/v1/...`). A breaking change goes to `/api/v2/...`; classify the bump from the OpenAPI diff (`oasdiff`), not the commit type (ADR-0048).
- **Event evolution:** additive (new optional fields) only on the existing topic; a breaking change means a new topic.
- **OpenAPI diff** is gated in CI against `main`.

## Reservation-bound delegated create (#16000)

`POST /api/v1/domestic-payments/delegated` is for the verified customer-edge service account only
(every other caller gets 403). The body carries `reservationId`, `delegationId`, `actingPartyId` and
the payment fields. The rail checks them against its projection of delegation-service's reservation
stream: the reservation must be RESERVED, and the delegation, delegate, debtor account, amount,
currency and `Idempotency-Key` must match it. Refusals are `409` with a `code`:
`RESERVATION_PROJECTION_PENDING` (retryable, `Retry-After`), `RESERVATION_NOT_RESERVED`,
`RESERVATION_MISMATCH` (neutral) or `IDEMPOTENCY_KEY_REUSED`; `503 ACCOUNT_AUTHORITY_UNAVAILABLE` is
retryable. A retry with the same key replays the one payment. The payment's events carry
`delegationId` and `reservationId`.

The create-time authority re-check (ADR-0375 D1) answers `409 DELEGATION_AUTHORITY_WITHDRAWN`
when the grant was revoked or no longer covers the account. It refuses a NEW debit only: a retry
with the key of the payment already bound to the reservation replays that payment, because the
money moved while the grant was live. A new key against a bound reservation is still refused.

## Customer submission lookup

`POST /api/v1/domestic-payments/submissions/lookup` is a read-only operation reserved for
the verified customer-edge service account. The original `Idempotency-Key` is sent as a
header. The JSON body carries `debtorAccountId` and the edge-generated
`customerSubmissionScope`. Postgres stores the scope with the original payment.

The response has `Cache-Control: no-store`. `FOUND` contains only `paymentId` and
current `status` alongside the outcome. `UNKNOWN` covers missing records, mismatched
account or scope, and legacy records without a customer binding. Roll out this provider
before enabling the customer-edge caller.

## Original business submission key on approval release

Verified customer-edge may send `X-OpenBank-Original-Submission-Key-Digest` when releasing a
mode-bound business approval. The existing `Idempotency-Key` remains the approval ID and the
request body remains the frozen rail instruction. The optional header carries lowercase SHA-256
of the exact original key as UTF-8 in the `openbank-domestic-approval-key-v1|` domain.

PostgreSQL reserves one original submission key across new releases and older direct payments.
An already accepted direct payment blocks a release with the same original key. A new release
also blocks a later direct submission of that key. Both return the existing generic 409 without
another payment or outbox event. An exact approval-ID replay requires the same digest as the
first release. Older callers without this header keep their existing replay contract.

V21 adds a nullable digest and the unique index. Rollback retains both as durable protection
for committed rows. A populated deployment needs an index build plan before sending the header.

### Reconcile a release whose rail response was lost

For a mode-bound release, verified customer-edge sends the approval ID as the rail key to
`/api/v1/domestic-payments/submissions/lookup` with the debit account, stored customer scope and
`originalSubmissionKeyDigest`. The lookup requires all four values. It echoes the stored digest
on `FOUND` so the edge can distinguish exact proof from an older provider's unqualified reply.
An ordinary direct lookup omits the digest and matches only rows stored without it.

### Dispatch a mode-bound approval

Send mode-bound releases to `POST /api/v1/domestic-payments/approval-releases` with the frozen
rail instruction, approval ID and original submission digest. The dedicated route requires the
digest before the payment transaction starts. Its absence on an older provider leaves the
release unavailable. General payment creation remains available for direct and legacy writes.

## Agent-origin reference (ADR-0400 D7)

`POST /api/v1/domestic-payments` accepts an optional `initiationOrigin` object
(`channel` = `MCP_PROPOSAL`, `proposalId`, `mcpClientId`, optional `mandateId` + `mandateRevision`)
only from the verified customer-edge workload; anyone else gets 403. It is stored with the payment
(immutable, V24 trigger), included in the idempotency fingerprint, and published on the created and
status-changed events, so disputes and fraud can see that a connected assistant's approved proposal
originated the payment. Identifiers only: no payee, amount or reference is duplicated.

## Staff proposals

[Unsigned proposal and independent disposition](operator-proposals.en.md) documents the isolated maker and checker endpoints.

The native status checker uses `GET /api/v1/domestic-payments/approvals/{id}/review` to inspect the pending bound transition.
An independent staff member sends a PATCH decision to that same path with its exact action, creation timestamp and fingerprint.
The domain service checks a live, complete and immutable request. The original maker must retry the status change through
the ordinary domain gates. The unsigned staff-order queue above has no execution transition.
