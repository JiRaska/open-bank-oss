# API & contracts

## Base path

- **Production base:** `http://openbank-account-service:8100/api/v1` (in-cluster)
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8100/q/openapi)
- **Swagger UI (dev):** [`/q/swagger-ui`](http://localhost:8100/q/swagger-ui)

## Authentication

All endpoints require a **Keycloak Bearer token** with realm `openbank`. Mutating operations are additionally role-gated:

In production, the `/api/*` routes use bearer authentication on both listeners. The plain HTTP
listener is on port 8100. The TLS listener on port 8443 also requires a trusted client
certificate for the connection, but that certificate does not authenticate an API caller by
itself: a request without a bearer token receives 401. The same route role checks apply on
either port. OPA decisions are enforced only when `AUTHZ_ENFORCE=true`.

| Role | Rights |
|---|---|
| `ROLE_VIEWER` | GET only |
| `ROLE_OPERATOR` | GET + open / freeze / unfreeze / close |
| `ROLE_COMPLIANCE` | GET + freeze / unfreeze (court orders) |
| `ROLE_ADMIN` | everything |

## Idempotence

All **POST / PUT / PATCH** require the header:

```
Idempotency-Key: <client-generated-uuid-v4>
```

Rules:
- Client generates a UUID v4 per logical request (NOT per HTTP retry).
- The key+endpoint is cached for 24 h in Redis. Same key + same body → returns the cached response (replay-safe).
- Same key + different body → **409 Conflict** with `code=idempotency-key-mismatch`.

## Key endpoints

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
- `account_outbox` row with the `AccountOpened` event (dispatcher publishes to Kafka in < 1 s).
- `audit-service` records the change (event consumer).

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

### Account standing

Every response that returns an account carries `standing`, the answer to "may money leave or
enter this account now" (ADR-0374 D4). Payment rails read it with the account instead of
interpreting `status`.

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

**Party standing.** When party-service reports a party as `SUSPENDED` or `CLOSED`, every `ACTIVE`
account the party owns is frozen. When the party is `ACTIVE` again those freezes are lifted. A
freeze placed through `POST .../freeze` is never lifted by a party event, and freezing an account
that is frozen because of its party makes the freeze the operator's. `reason` is `ACCOUNT_FROZEN`
in both cases. No customer notification is sent for a party-standing freeze.

**Customer notification.** A freeze through `POST .../freeze` requests the `ACCOUNT_FROZEN`
notification with the account number only. The recorded reason stays on `AccountStatusChanged` for staff
and audit.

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

Unified via `openbank-libs.api.ApiError`:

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

| HTTP | code | When |
|---|---|---|
| 400 | `validation-failed` | DTO validation (Iban, Currency, …) |
| 401 | `unauthorized` | missing / invalid token |
| 403 | `forbidden` | role missing for the endpoint |
| 404 | `account-not-found` | ID does not exist |
| 404 | `PROTECTION_ACCOUNT_NOT_FOUND` | protected-account status of an unknown account |
| 404 | `PROTECTION_PARTY_NOT_FOUND` | protected-account status of an unknown party |
| 409 | `idempotency-key-mismatch` | replay with a different body |
| 409 | `account-already-closed` | close has already happened |
| 422 | `account-frozen` | mutation on a frozen account |
| 422 | `insufficient-authorization` | not OWNER for this operation |
| 422 | `PRODUCT_REVISION_NOT_PUBLISHED` | opening a product with no published catalog revision to pin (ADR-0341 D1) |
| 503 | `PRODUCT_CATALOG_UNAVAILABLE` | product catalog unreachable at opening; nothing persisted, retry after `Retry-After` |
| 429 | `rate-limited` | per-token quota |
| 500 | `internal-error` | unexpected error (with correlationId for support) |

## Events

Topic: `openbank.account.events.v1` (CloudEvents binding, JSON).

| Event type | Trigger | Payload (key fields) |
|---|---|---|
| `account.opened.v1` | POST /accounts | id, iban, ownerPartyId, type, currency, openedAt |
| `account.frozen.v1` | POST .../freeze | id, reason, reference, frozenAt, expiresAt |
| `account.unfrozen.v1` | POST .../unfreeze | id, reason, unfrozenAt |
| `account.closed.v1` | POST .../close | id, reason, closedAt, finalBalance |
| `authorization.granted.v1` | POST .../authorizations | accountId, partyId, role, scope |
| `authorization.revoked.v1` | DELETE .../authorizations/{id} | accountId, partyId, revokedAt |

Events are **append-only**; corrections are made through a compensating event (e.g. `account.unfrozen.v1`), not by rewriting.

## Backward compatibility

- **API version in URL** (`/api/v1/...`). Breaking changes = `/api/v2/...`, v1 runs in parallel for 6 months.
- **Event version in topic name** (`...v1`). Schema evolution: only additive (adding optional fields), breaking = new topic.
- **OpenAPI diff** in CI against `main` — fail when a removed endpoint or a required-added field appears without a version bump.

## Listener authentication

Under `/api/*` the bearer mechanism is the only accepted authentication on both listeners, and the permission now requires an authenticated caller rather than permitting everyone. A trusted client certificate on the mTLS listener is transport authentication only. A route that carries no security annotation of its own is therefore refused without a bearer. The public metadata routes `GET /api/v1/info` and `GET /api/v1/config` are explicitly permitted without one.

## Account list cursor pagination

The party list, search and ACTIVE sweep return the effective page size as `pagination.limit`.
When `pagination.hasNextPage` is true, pass the opaque `pagination.nextCursor` unchanged as the
next request's `cursor`. The last page has `hasNextPage: false` and omits `nextCursor`.

`GET /api/v1/accounts?partyId=...` returns a party's accounts ordered by account type first (current, then savings, then other types) and by id within a type. The cursor is still the opaque encoding of the last returned account id. To continue a page the service reads that account back, restricted to the same party, takes its account type, and returns the rows that sort strictly after it in that same ordering. Comparing the id alone would skip savings accounts whose id is lower than the last current account's id. A cursor that is malformed, names no account, or names an account owned by a different party is rejected with `400`, so a cursor cannot be used to probe another party's accounts.

**Customer scope (list and search).** A customer-acting caller (edge client `azp`) may list only its own party: `partyId` must equal `X-Customer-Party-Id`, otherwise `404` and nothing is read; without the header the answer is `404`. `GET /api/v1/accounts/search` is scoped to the caller's party inside the repository query, so the rows, `hasNextPage` and the cursor all derive from the caller's own accounts. Staff and machine callers are unscoped, as before.


### Deposit account roster for GSFT

`GET /api/v1/accounts/reporting/deposits?asOf=YYYY-MM-DD` returns the account number, account type,
currency and holder ID for deposit accounts that existed at the end of the Czech calendar day.
Frozen and dormant accounts are included. A closure at or after the next midnight leaves the
account in the roster for the requested day. The cursor is scoped to that date. Account service
accepts this request only from the verified tax-reporting service identity.

**Customer scope (#17843).** Account reads and pocket/goal/nickname/close changes that customer-edge
forwards carry `X-Customer-Party-Id`; the account must belong to that party or the answer is 404.
Whether a call is made for a customer is decided by the verified caller (libs `CustomerContext`), not
by the header's presence: customer-edge's own service-account without the header gets the same 404.
Staff and machine callers without the header keep the reach their OPA grant decides. The
`/authorizations/effective` read answers 404 the same way, also for an account with no owner entry.
The savings-withdrawal proposal list follows the same rule: customer-edge without the header is
refused, and a customer-scoped list shows only proposals that party may see. Staff without the
header still read the operator inbox.

## Protected-account status (API 1.40.0)

Two reads report whether a Czech protected account (o.s.ř. §304c) is established:

| Read | Who may call it |
|---|---|
| `GET /api/v1/accounts/{accountId}/protection` | Signed-in staff with one of the roles operator, supervisor, compliance, auditor, or one of the four legal roles. No machine. |
| `GET /api/v1/parties/{partyId}/protection` | The same staff, and two machines: customer-edge's own client, for the customer channel, and party-service's own client, before it merges a party. |

Everyone else gets 403, including admin, viewer, every other machine and a person who holds only
`ROLE_API`. Neither machine has access to any other protected-account operation. customer-edge checks that the
customer asks about their own party; account-service does not repeat that check.

The party read reports the established request if there is one, otherwise the newest request still in
progress, otherwise no request. A withdrawn request is not reported.

| Field | Meaning |
|---|---|
| `protected` | `true` only when the reported request is `ESTABLISHED`. |
| `requestId`, `status` | The reported request; both are null when there is none. |
| `designatedAccountId`, `designatedAt` | The protected account and the date it was established; null until then. |
| `protectedAmount`, `remaining` | Not modelled yet, always null. |
| `withdrawalPending` | Party read only. `true` when a withdrawal of the reported request was recorded and awaits confirmation by a second identity. It does not say who recorded it or why. |
| `requestInProgress` | Party read only. `true` when at least one request of the party is neither `ESTABLISHED` nor `WITHDRAWN`, also when the reported request is an established one. A missing field means unknown. |

An unknown account answers 404 with the code `PROTECTION_ACCOUNT_NOT_FOUND`. A party with neither an
account nor a protected-account request here answers 404 with `PROTECTION_PARTY_NOT_FOUND`. Any other
answer outside 2xx, including a 404 without these codes, means the status is unknown. The caller must
not present it as protection or as its absence.

account-service does not move a request when parties are merged. party-service therefore refuses to
merge a party while `requestInProgress` is `true` or cannot be read. How to look for requests stranded
earlier is in the runbook `docs/runbooks/protected-account-rollout-rollback.md`.

## Payment limit reservations

Requests must carry the canonical payment UUID in the `Idempotency-Key` header for every operation. A missing or mismatched key returns 400 before any write.

Only the domestic, SEPA and SEPA instant payment services may call these operations. The service
checks the token subject, authorized client and service-account username even in advisory mode.
It returns 403 to other callers. Only the service that reserved the amount can confirm or release it.

| Operation | When the payment service calls it |
|---|---|
| `POST /api/v1/accounts/{accountId}/payment-limit-reservations` | Before it submits the payment. |
| `POST .../{paymentId}/confirm` | The payment was accepted. |
| `POST .../{paymentId}/release` | The payment definitely did not happen. |

A payment service that gets no answer must not submit the payment. If the outcome of a submitted
payment is unknown, the reservation stays open.

The account-service deployment supplies `OPENBANK_ACCOUNT_PAYMENT_LIMITS_DEFAULTS` in major currency
units. The same amounts apply to personal and business accounts.

| Account currency | Per payment | Per account per calendar day |
|---|---:|---:|
| CZK | 100,000.00 | 200,000.00 |
| EUR | 4,000.00 | 8,000.00 |

An amount equal to the ceiling fits. One haléř or cent over it is refused. Open reservations and
confirmed payments count together across all three rails. The day starts at midnight in Prague.
A release restores capacity for the original reservation day. No currency conversion applies.

The `openbank.account.payment-limits.defaults` setting takes comma-separated
`CURRENCY:perPayment:perDay` entries. The service validates these against
`payment-limits/ceilings-v1.txt` at startup, before accepting reservations. A deployment may set
lower limits. An unapproved currency or either amount above the approved ceiling prevents startup.
Changing the bank's ceilings requires independent review and a new policy revision (ADR-0374 D5).

A currency omitted from the deployment still returns 503. The policy supplies no fallback amounts.
An unset configuration leaves reservations unavailable. Each rail has its own activation switch.

These limits are one value per currency for the whole bank, for now. ADR-0374 plans to take them from the
product catalogue, per product.

## Independent operator review

For freeze, unfreeze, close, use `/api/v1/accounts/{id}/lifecycle-proposals/{operation}`.
Both staff members need the operation's own entitlement, a verified person identity and a passkey step-up within five minutes.
GET `/state` supplies the source status, destination and revision. POST a revision and a short case reference
without personal information. Only a 202 receipt with status `PENDING` identifies this proposal.
The proposal expires after fifteen minutes. A different person with a different login reads
`/{approvalId}/review` and sends PATCH `/{approvalId}` with the exact fingerprint and an explicit
boolean vote. Rejection never changes the resource. Approval checks the current state again and
the database compares the revision on write. Generic approvals cannot dispatch these actions.

The approval store reserves execution before the database mutation. Only a successful PATCH response
with `EXECUTED` confirms application. On an uncertain result, reconcile the audit and live resource
before making another proposal. Never automatically repeat a vote.

Only administrators may close an account. Unfreeze requires an operator freeze. Release and closure require a fresh legal standing without active restrictions.

### Retrying a proposal

Send `Idempotency-Key` on every proposal POST (1–128 characters using letters A–Z, a–z, digits,
period, underscore, colon or hyphen). The operator console uses the reviewed ticket's request UUID.
A retry within 24 hours returns the original 202 receipt if its transition, target, reason and revision
match. A changed request or an unresolved submission returns 409. Reconcile uncertain outcomes in the
staff inbox. Keep the key and never assume the original queue receipt confirms execution.
