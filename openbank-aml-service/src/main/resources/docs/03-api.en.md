# API & contracts

## Base path

- **In-cluster base:** `http://openbank-aml-service:8117/api/v1` (app port 8117)
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8117/q/openapi)
- **Swagger UI:** [`/api/docs`](http://localhost:8117/api/docs) (`quarkus.swagger-ui.always-include=true`)
- **API version:** `v1` (`openbank.api.version=1`, URL prefix `/api/v1`)

> **Contract note:** the checked-in `openapi.yaml` is partly out of date relative to the implemented `AmlCaseResource` — it documents different field names (e.g. `triggerType`/`riskScore`/`decision`) and a different status enum (`SAR_FILED`, `NO_ACTION`, …). **This page documents the contract actually served by the code.** The OpenAPI document should be re-synced to the resource (tracked as a follow-up).

## Authentication & authorization

All endpoints require a **Keycloak Bearer token** (realm `openbank`, OIDC). Mutating operations are role-gated via `@RolesAllowed`:

| Endpoint | Required role(s) |
|---|---|
| `POST /api/v1/aml/cases` | `ROLE_OPERATOR`, `ROLE_ADMIN` or `ROLE_COMPLIANCE` |
| `GET /api/v1/aml/cases` / `GET .../{caseId}` | authenticated (no extra role) |
| `PUT /api/v1/aml/cases/{caseId}/decision` | `ROLE_OPERATOR`, `ROLE_ADMIN` or `ROLE_COMPLIANCE` |

The decision endpoint additionally carries `@Authorize(action = "amlCase.updateDecision", resource = "#caseId")` — an OPA policy check via the sidecar PDP (ADR-0034). Authz is **advisory** by default (`authz.enforce=false`): denies are logged at WARN and the request still proceeds; flip with `AUTHZ_ENFORCE=true`.

### Production mTLS listener

The AML case API and its subpaths require OIDC bearer authentication on both the
plain HTTP listener and the mTLS listener, even if a new route omits a role annotation.
A trusted client certificate authenticates the TLS connection only; callers must
also send their bearer token. A certificate without a bearer token receives 401,
while a missing trusted certificate fails the TLS handshake before HTTP. Shared
public build-info/config endpoints and management health remain reachable without a
bearer. The endpoint roles and OPA authorization checks still apply.

## Idempotence

`POST /api/v1/aml/cases` **requires** the header:

```
Idempotency-Key: <client-generated-key>
```

Rules:
- The header must be non-blank (otherwise the request is rejected).
- The key is cached in Redis. A replay with the same key returns the cached response with header `X-Idempotency-Replayed: true`.
- The key is also persisted as a unique `idempotency_key` column on the case row — a redelivered create reuses the existing case rather than creating a duplicate. (The onboarding consumer uses `"<partyId>:CUSTOMER_ONBOARDING"` as its key.)

Keys starting with `aml-` and ending with `-FRAUD_REVIEW` belong to the domestic-payment
service's own authenticated machine identity. Other callers receive 403 even when they
may otherwise create AML cases or replay a cached response. The identity check happens
before any Redis reservation or replay; ordinary case keys keep their existing behavior.

## Endpoints

### Create AML case

```http
POST /api/v1/aml/cases
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b

{
  "partyId": "f0a1...uuid",
  "accountId": null,
  "transactionId": null,
  "customerReference": "CUST-00042",
  "screeningType": "TRANSACTION_MONITORING",
  "riskLevel": "HIGH",
  "alertCode": "TXN_THRESHOLD",
  "alertDetail": "Aggregate > 15k EUR / 24h",
  "matchedEntity": null
}
```

```http
201 Created
Location: /api/v1/aml/cases/{caseId}
Content-Type: application/json

{
  "id": "...uuid",
  "idempotencyKey": "5e9f8b6a-...",
  "partyId": "f0a1...uuid",
  "accountId": null,
  "transactionId": null,
  "customerReference": "CUST-00042",
  "screeningType": "TRANSACTION_MONITORING",
  "riskLevel": "HIGH",
  "status": "UNDER_REVIEW",
  "alertCode": "TXN_THRESHOLD",
  "alertDetail": "Aggregate > 15k EUR / 24h",
  "matchedEntity": null,
  "decisionReason": null,
  "assignedAnalyst": null,
  "decidedBy": null,
  "screenedAt": "2026-06-09T10:42:13Z",
  "decidedAt": null,
  "createdAt": "2026-06-09T10:42:13Z",
  "updatedAt": "2026-06-09T10:42:13Z"
}
```

- `screeningType` ∈ `CUSTOMER_ONBOARDING | TRANSACTION_MONITORING | PERIODIC_REVIEW | MANUAL_INVESTIGATION`
- `riskLevel` ∈ `LOW | MEDIUM | HIGH | CRITICAL` — `HIGH`/`CRITICAL` open `UNDER_REVIEW`, `LOW`/`MEDIUM` open `OPEN`.
- **Side-effects:** an `aml_outbox` row with `aml.case.created.v1`; the dispatcher publishes to Kafka within seconds.

### Get AML case

```http
GET /api/v1/aml/cases/{caseId}
```
`200 OK` with the case body, or `404` if the id does not exist.

### List AML cases

```http
GET /api/v1/aml/cases?status=UNDER_REVIEW&partyId=...&screeningType=TRANSACTION_MONITORING&limit=50&offset=0
```
All query params optional. `limit` defaults to 50 (clamped to 1..200 server-side); `offset` defaults to 0. Returns a JSON array of case bodies.

### Update decision

```http
PUT /api/v1/aml/cases/{caseId}/decision
Content-Type: application/json

{
  "targetStatus": "CLEARED",
  "decisionReason": "No adverse match after review",
  "assignedAnalyst": "analyst-7",
  "decidedBy": "analyst-7"
}
```

- `targetStatus` must be a valid transition from the current status (see the state machine in [02 — Architecture](./02-architecture.md)).
- `decidedBy` in the body is **ignored** (deprecated): the decider is the authenticated caller (ADR-0371). `decisionReason` is mandatory when `targetStatus = BLOCKED`.
- A case opened by the pack evaluation (a pack-monitoring case; not a `TRANSACTION_MONITORING` case a payment rail opened) can only be moved to `UNDER_REVIEW` here; closing or escalating it answers 409 and goes through a disposition proposal (below). To a caller without `ROLE_COMPLIANCE` such a case answers 404 and is absent from the list. Every case response carries `requiresFourEyesDisposition` (true exactly for such a case), so a client knows which flow to offer before the officer writes a rationale.
- Every case response carries `movementService`: the service that opened the case, taken from its authenticated machine identity and never from the request (`openbank-domestic-payment`, `openbank-sepa-payment`, `openbank-sepa-instant`, `openbank-fx-service`). `transactionId` is an id in THAT service (a payment or conversion id), so a client resolves it there. `null` means a case opened by staff, by aml-service itself, or before the opener was recorded (older rows cannot be backfilled).
- **Side-effects:** the transition + an `aml.case.status_changed.v1` event commit atomically via the outbox.

### Decision on a held payment's case (four-eyes, ADR-0374 point 3)

A case the held-payment intake opened (`origin = PAYMENT_HOLD_INTAKE`) releases or rejects a held payment when it is decided, so two analysts decide it. When the rail names who created the payment, that person can neither propose nor confirm (409). While that person is not known, because the rail names nobody or an account without the person behind it, the case cannot be cleared (409). It can still be blocked. A `service-account-` creator counts as known. `PUT /decision` refuses `CLEARED` and `BLOCKED` on such a case with 409 and names the routes below; `UNDER_REVIEW` and `ESCALATED` stay single-step.

| Method | Path | Action | Result |
|---|---|---|---|
| `POST` | `/api/v1/aml/cases/{caseId}/hold-decision/proposal` | `amlCase.holdDecision.propose` | 201. Body `{"outcome":"CLEAR"\|"BLOCK","reason":"..."}`. Records who proposed what, bound to the proposer's person (`person_id` claim), open 24 h; no status change, no event. A new proposal is refused (409) while one is pending; it may follow a withdrawal or expiry. |
| `GET` | `/api/v1/aml/cases/{caseId}/hold-decision/proposal` | `amlCase.read` | The pending proposal; 404 if none. |
| `POST` | `/api/v1/aml/cases/{caseId}/hold-decision/withdrawal` | `amlCase.holdDecision.withdraw` | 200 with the proposal. Only the proposer's person (any of their accounts) withdraws; otherwise 409. No event. |
| `POST` | `/api/v1/aml/cases/{caseId}/hold-decision/confirmation` | `amlCase.holdDecision.confirm` | 200 with the case. The caller must be a different PERSON than the proposer (`person_id`, so a second account of the proposer is refused), carry a second factor (`amr` contains `otp`), and restate the pending, unexpired outcome and reason; otherwise 409. Moves the case to `CLEARED` (CLEAR) or `BLOCKED` (BLOCK) and writes `aml.case.status_changed.v1` with `origin`. |

Both writes need `ROLE_COMPLIANCE` and a human staff token: a service account holding the role is refused with 403. The proposer and the confirmer are the authenticated callers, never fields of the body. The rule lives in the `AmlCase` aggregate, so no route can decide such a case with one analyst. Every other case keeps its existing routes, responses and events unchanged.

## Error model

Unified via `openbank-libs` `ApiError` (`{ correlationId, status, code, message }`):

| HTTP | code | When |
|---|---|---|
| 400 | validation | missing `Idempotency-Key`, bad enum value, malformed body |
| 401 | unauthorized | missing / invalid token |
| 403 | forbidden | role missing, or OPA deny (when enforcing) |
| 404 | `not-found` | `AmlCaseNotFoundException` — case id does not exist |
| 409 | `conflict` | `InvalidAmlCaseStateTransitionException` — illegal state transition |
| 500 | internal-error | unexpected error (with correlationId for support) |

## Events

Outbound topic: `openbank.aml.events` (JSON; partition key = case aggregate id; headers `ce-id` / `idempotency-key` / `ce-type`).

| Event type | Trigger | Payload (key fields) |
|---|---|---|
| `aml.case.created.v1` | `POST /aml/cases` or onboarding consumer | caseId, idempotencyKey, partyId, accountId, transactionId, customerReference, screeningType, riskLevel, status, alertCode, matchedEntity, occurredAt, origin (held-payment intake only) |
| `aml.case.status_changed.v1` | `PUT .../decision` | caseId, partyId, previousStatus, newStatus, decisionReason, assignedAnalyst, decidedBy, occurredAt, transactionId, alertCode, idempotencyKey |

Inbound topic: `openbank.party.events` — consumed for `PARTY_CREATED` (group `openbank-aml-service`, `auto.offset.reset=earliest`).

Events are **append-only**; corrections are made through a follow-up transition event, not by rewriting.

## Backward compatibility

- **API version in URL** (`/api/v1/...`). Breaking changes ⇒ `/api/v2/...`. The two version axes (release `version.txt` vs `openapi.yaml:info.version`) are independent (ADR-0048).
- **Event version in the type suffix** (`...v1`). Schema evolution is additive (optional fields); breaking changes get a new version suffix.
- **OpenAPI diff** in CI against `main` — but note the current spec drift above must be reconciled first.

## AML case creation caller identity

The `POST /api/v1/aml/cases` role gate admits `ROLE_API` for the named domestic-payment, SEPA-payment, SEPA-instant and FX service accounts. The resource then binds each machine caller to its verified JWT `azp`, subject and Keycloak service-account username; a role or username alone does not authorize case creation. Staff roles remain usable from verified interactive user sessions.

HTTP authentication fixtures exercise interactive staff JWT claims alongside their roles. Negative unauthenticated Pact interactions remain in their separate provider test without a synthetic identity.


## Monitoring dispositions and the suspicious-transaction report (ADR-0371)

`ROLE_COMPLIANCE` only, human principals only. Every actor is the authenticated caller. Full schemas are in `openapi.yaml`.

| Method and path | Action | Notes |
|---|---|---|
| `POST /api/v1/aml/monitoring/cases/{caseId}/disposition-proposals` | `amlMonitoring.propose` | `disposition` `CLEAR` or `REPORT`, `outcomeCode` from the outcome vocabulary; one open proposal per case |
| `POST /api/v1/aml/monitoring/disposition-proposals/{proposalId}/decision` | `amlMonitoring.decide` | a second, different person; the proposer gets 422 |
| `GET /api/v1/aml/monitoring/disposition-proposals` | `amlMonitoring.inspect` | proposals awaiting a decision |
| `GET /api/v1/aml/monitoring/outcomes` | `amlMonitoring.inspect` | the outcome vocabulary `outcomeCode` is resolved against (id, revision, hash, code/label/meaning); clients offer these codes instead of keeping a copy |
| `POST /api/v1/aml/reports` | `amlReport.draft` | links the party's own monitoring cases and booked movements |
| `GET /api/v1/aml/reports`, `GET /api/v1/aml/reports/{reportId}` | `amlReport.inspect` | |
| `POST /api/v1/aml/reports/{reportId}/approval` | `amlReport.approve` | a second, different person; the drafter gets 422 |
| `POST /api/v1/aml/reports/{reportId}/filing` | `amlReport.file` | records a filing made **outside** this system: reference, instant, outcome code |
| `POST /api/v1/aml/reports/{reportId}/withdrawal` | `amlReport.withdraw` | only before filing; needs an outcome code |

- An unknown `outcomeCode` answers 400. The codes are data (`aml/decision-outcomes.provisional.json`), not an enum in the API.
- The service submits nothing to any authority. `FILED` means a named officer recorded a filing.
- The filing record is the FAU evidence: `filingReference` is the FAU registration number, `filedAt` the FAU submission time (not in the future, not before approval), and the optional `receiptSha256` the hex SHA-256 of the FAU receipt document (64 hex characters, stored lower-case, read back as `filingReceiptSha256`; anything else is a 400).
- `aml.report.state_changed.v1` on `openbank.aml.events` carries `reportId`, `state` and `occurredAt` only.
