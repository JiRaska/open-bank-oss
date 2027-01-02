# API & contracts

## Base path

- **Public base:** `https://customer.open-bank.tech/customer/v1` (sandbox)
- **In-cluster app port:** 8128
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8128/q/openapi) — source: `src/main/resources/openapi.yaml` (`info.version: 1.88.0`)

The contract **is** formalised in `openapi.yaml`. The URL prefix is `/customer/v1` (note: this is the edge's own customer-facing version axis, distinct from each upstream's `/api/v1`).

## Authentication

### Inbound (caller → edge)

A **Keycloak Bearer token** from the `openbank-customers` realm. The issuer is pinned to the realm's public URL (`QUARKUS_OIDC_TOKEN_ISSUER`, default `https://kc.open-bank.tech/realms/openbank-customers`); roles are read from `realm_access/roles`.

| Route | Auth |
|---|---|
| `POST /onboarding/start` | **anonymous** (`@PermitAll`, hosted in `OnboardingResource`) |
| `GET /app/version-policy`, `GET /app-copy` | **anonymous** (`@PermitAll`, own resource classes) |
| everything else | `ROLE_CUSTOMER` required (`@RolesAllowed`, class-level on `CustomerEdgeResource`) |

Lazy authentication (`quarkus.http.auth.proactive=false`) keeps the public route truly anonymous while all other routes still 401 without a valid customer token.

### Outbound (edge → upstream)

The customer token is **not** forwarded. The edge fetches a service-account token via `client_credentials` against the operator `openbank` realm (`openbank-edge` client; secret supplied at runtime via `OPENBANK_UPSTREAM_CLIENT_SECRET`) and passes the caller's party via the `X-Customer-Party-Id` header.

## Reject reasons

A payment answer shows a reject reason only when the customer can act on it: `INSUFFICIENT_FUNDS`, `INVALID_ACCOUNT_NUMBER`, `INVALID_BANK_CODE`, `BENEFICIARY_ACCOUNT_CLOSED`, `INVALID_IBAN`, `INVALID_BIC`, `AMOUNT_LIMIT_EXCEEDED` or `TECHNICAL_ERROR`. Any other reason, including one added to a rail later, reads `DECLINED`. Details and the rail's processing fields (`submittedAt`, `updatedAt`, `aggregateRevision` and similar) are left out. This holds for every rail, domestic included. A refused request (4xx) keeps its field-level validation details; an error text that names an unlisted reason or a control reads `The request was not accepted`.

## Idempotency

The edge does **not** store idempotency keys. For routes whose upstream requires one, the caller's `Idempotency-Key` header is forwarded:

- **`POST /domestic-payments`, `POST /sepa-payments`** — `Idempotency-Key` is **required** by the contract and forwarded so an app retry replays rather than duplicates.
- **`POST /sca/challenges`** — `Idempotency-Key` is optional and forwarded when present.
- **`POST /onboarding/start`** — the edge generates a fresh key per call (each onboarding attempt is a distinct party); a stable client-supplied key is a future enhancement.
- A blank/absent key on a forwarded POST falls back to an edge-generated UUID so the upstream contract is always satisfied.

## Endpoint summary

All paths are under `/customer/v1`. Scopes are the OAuth scopes declared in `openapi.yaml`.

| Method & path | Scope | Notes |
|---|---|---|
| `POST /credit-applications/{applicationId}/decline-review` | none | Request human review of an automated decline of the applicant's application; the applicant is the caller, or the company in a mandate-checked `X-Acting-For`. Requires an idempotency key. Upstream text is not passed through: 409 carries a `reason` code, and any undocumented Lending answer is a 502. The app must not offer this before #19273 |
| `GET /accounts` | `accounts:read` | list the caller's accounts; optional `cursor` query parameter (forwarded unchanged to account-service). Accounts shared with the caller (ACTIVE delegation grants with read capability) are appended to `data` on the first page only (no `cursor`), marked `sharedWithMe: true`, and raise `pagination.totalCount`; they sit outside cursor pagination |
| `GET /accounts/{accountId}` | `accounts:read` | 403 if not owner |
| `GET /me/protected-account` | `accounts:read` | Only the first-party app's own session; acting-for, delegated and third-party sessions get 403. Own party comes only from the token's `party_id`; strict response projection. An upstream 404 with code `PROTECTION_PARTY_NOT_FOUND` becomes `{"protected":false,"status":"NONE"}`; every other upstream failure, including any other 404 and an unverifiable party merge, becomes a bare 502. `NONE` can lag a party merge by up to 300 seconds, the lifetime of a verified "not merged" answer. |
| `GET /me/protected-account/accounts/{accountId}` | `accounts:read` | 200 only for the caller's own designated account; other account IDs, including malformed UUIDs, return the same 404 |
| `GET /balances/{accountId}` | `accounts:read` | 403 if not owner; answers `{"balances": [...]}`, one entry per currency (not a bare array) |
| `GET, PUT /balances/{accountId}/{currency}/low-balance-alert` | `accounts:read` / `accounts:write` | Owner only; PUT sets `enabled`, `threshold`, `rearmMargin`; GET is 404 until configured. Delivery is default-off and inbox-only. |
| `GET /transactions?accountId=&limit=&cursor=` | `accounts:read` | ownership-enforced; `cursor` URL-encoded |
| `GET /statements/{accountId}` | `accounts:read` | period-close list |
| `GET /statements/{accountId}/{currency}/{legalSequence}?format=` | `accounts:read` | render camt.053 / MT940 / PDF; format & currency allow-listed |
| `GET /notifications?limit=&page=` | `accounts:read` | party-scoped page, total and exact unread count |
| `GET /notifications/unified?limit=&partyId=&cursor=` | `accounts:read` | newest 1–100 items across the person and current company mandates; optional authorized origin filter and keyset cursor |
| `GET /notifications/{id}?partyId=` | `accounts:read` | notification detail; origin `partyId` from unified items selects an authorized profile |
| `PATCH /notifications/{id}/read?partyId=` | `accounts:read` | mark an authorized origin notification read |
| `PATCH /notifications/read-all?partyId=` | `accounts:read` | mark every notification of the selected or an authorized origin profile read |
| `GET /profile` | `accounts:read` | the caller's own party profile |
| `POST /domestic-payments` | `payments:initiate` | enriched; `Idempotency-Key` required |
| `POST /sepa-payments` | `payments:initiate` | enriched; `Idempotency-Key` required |
| `POST /sca/parties/{partyId}/devices` | `sca:enroll-device` | 403 if partyId ≠ JWT party |
| `POST /sca/challenges` | `sca:decide` | partyId injected from JWT |
| `GET /sca/challenges/{id}` | `sca:decide` | challenge status; the customer's own only, otherwise `404` |
| `POST /sca/challenges/{id}/decision` | `sca:decide` | record device decision |
| `POST /devices` | `accounts:read` | register push token; partyId from JWT |
| `GET /devices` | `accounts:read` | list devices (tokens never returned) |
| `POST /onboarding/start` | *(anonymous)* | create `PENDING_ACTIVATION` party |
| `POST /onboarding/account` | `accounts:read` | open first account after KYC gate |
| `GET /products/term-deposits` | `accounts:read` | discover active public term-deposit offers |
| `GET /products/term-deposits/{productId}` | `accounts:read` | read one offer and its conditions |
| `POST /term-deposits` | `accounts:read` | open a term-deposit account after KYC |
| `GET /holdings` | `wealth:read` | the caller's declared off-platform holdings (ADR-0301) |
| `POST /holdings` | `wealth:write` | declare a holding; the valuation source is always `CUSTOMER_DECLARED` |
| `GET /holdings/{holdingId}` | `wealth:read` | 404 unless the caller owns it |
| `PUT /holdings/{holdingId}/valuation` | `wealth:write` | revalue; the previous value stays in the history |
| `GET /holdings/{holdingId}/valuations` | `wealth:read` | valuation history, newest first |
| `DELETE /holdings/{holdingId}` | `wealth:write` | withdraw; 409 `HOLDING_LOCKED` while pledged |

Customer Edge reports ACTIVE only when Account reports an established status, a true protection flag, and a valid designated account ID. An incoherent Account response returns a non-cacheable 502 on both views. The account-specific view returns 404 for an account other than the verified designation.

MCP payment draft notifications can include a `proposalId` in both lists and in detail requested with the origin `partyId`. This opens the draft in the app for review and signing.

### Unified notification inbox

Omitting `partyId` merges the authenticated person and every company in the current mandate inventory. Each item carries its origin `partyId`; pass that value to the detail and mark-read routes when opening a company item. An explicit `partyId` filter must belong to the person or a current mandate. The response contains up to 100 items with `page: 0` and an opaque `nextCursor`; send it back as `cursor` to read older items. The cursor is bound to the authorized profile set, so a changed mandate inventory or filter requires starting again, and new arrivals do not shift an older page. An invalid or foreign cursor returns 400. A cursor page also returns 502 when the notification provider does not confirm keyset mode, so a rolling deployment cannot silently repeat the first page. `total` and `unreadCount` sum the party responses seen during this request, so concurrent writes do not form one atomic snapshot. A failed mandate inventory returns 503; an unauthorized filter returns 403; a failed or mismatched party feed returns 502 without partial items.

## Selected requests

### Initiate a domestic payment (enriched)

The app sends a lightweight body; the edge resolves the debtor IBAN→BBAN + legal name and forwards the full instruction.

```http
POST /customer/v1/domestic-payments
Authorization: Bearer <customer JWT>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b
Content-Type: application/json

{
  "debtorAccountId": "11111111-1111-1111-1111-111111111111",
  "amount": "250.00",
  "currency": "CZK",
  "creditorAccountNumber": "2000145399/0800",
  "creditorName": "Jan Novák",
  "variableSymbol": "12345",
  "reference": "Invoice 2026-1"
}
```

The edge enriches `debtorAccountNumber`/`debtorBankCode` (from the account's Czech IBAN), `debtorName` (party-service), splits the creditor `number/bankcode`, maps `reference`→`messageForPayee`, defaults `priority=STANDARD`, then forwards to `domestic-payment-service`. Money does not move — initiation creates and screens only; settlement is SCA-gated.

The domestic rail accepts CZK only. Another currency returns `400 CURRENCY_NOT_ALLOWED` before account lookup, delegated spend reservation, or SCA; the `Idempotency-Key` remains available for a valid retry. A caller without debit authority receives the same `403` whether the account or a delegation exists, so this response does not reveal either.

**Delegated payments and the spend reservation (#16000).** A delegate's payment first reserves its amount against the grant's cumulative ceiling in delegation-service. With `openbank.edge.delegated-payment-bound-create.enabled=false` (the default) the edge creates the payment on the ordinary domestic route and confirms the reservation as soon as the rail accepts it, so a payment later REJECTED or CANCELLED keeps the headroom consumed. With the switch on, the edge creates the payment on domestic-payment's reservation-bound route with the reservation's own `Idempotency-Key` and never confirms it: the payment's outcome settles the reservation in delegation-service, so a rejected payment gives the headroom back. A refused bind answers `409 PAYMENT_NOT_ACCEPTED`; the edge releases the reservation itself only when the rail's refusal proves nothing was bound and the reservation is not a replay, otherwise delegation-service settles it; a rail that is not ready yet is retried (bounded, honouring `Retry-After`) and then answers `503 PAYMENT_TEMPORARILY_UNAVAILABLE` with the reservation released (retry with a new key); a lost rail answer is `503 PAYMENT_STATUS_UNKNOWN` with the reservation kept (retry with the same key). Owner payments never change. Turn the switch on only after delegation-service's outcome consumer and the rail's bound route are live.

**Withdrawn delegation on a bound create.** When the rail refuses a delegated bound create with `DELEGATION_AUTHORITY_WITHDRAWN` (the grant was revoked or suspended after the reservation), nothing was bound, so the edge releases the spend reservation exactly once, without retrying, and the customer receives the neutral `409 PAYMENT_NOT_ACCEPTED` with no delegation detail. A replayed reservation (`X-Idempotency-Replayed`) skips the release; delegation-service settles it.

### Start onboarding (anonymous)

```http
POST /customer/v1/onboarding/start
Content-Type: application/json

{ "partyType": "INDIVIDUAL", "legalName": "Jana Nováková", "email": "jana@example.com" }
```

```http
201 Created
{ "partyId": "…", "status": "PENDING_ACTIVATION" }
```

### Open first account after KYC

`POST /onboarding/account` requires `ROLE_CUSTOMER`. The edge reads the party from party-service and forwards to account-service **only if `status == ACTIVE`**, injecting `partyId` from the JWT.

### Term deposits

The app discovers offers through `GET /products/term-deposits`; the edge filters the operator
catalogue to products that are `ACTIVE`, public and valid today. Each offer carries its rate, fixed
term, deposit limits, early-withdrawal conditions and terms links. To open one, call
`POST /term-deposits` with only `{ "productId": "…" }` and an `Idempotency-Key`. The edge derives
`TERM_DEPOSIT` and the currency from that offer rather than trusting client-supplied values, then
applies the same ACTIVE-KYC and authoritative-legal-name gate as account opening. Creating the
account is separate from funding it: the app follows with its normal account-funding flow.

### Company payment batch drafts

`/business/payment-batches` lists and creates drafts; `/{id}` reads one draft and
`/{id}/items` replaces its items. These routes are disabled by default with
`openbank.edge.business-payment-batches.enabled=false` and return 404 until explicitly enabled.
They require a customer token and `X-Acting-For` naming a company for which the human caller has
an active mandate. The edge derives both parties from the token and mandate inventory; the body
cannot select them. It sends the company and human identities to domestic-payment using service
credentials. A draft does not submit or dispatch money.

Creation requires `Idempotency-Key` (1–128 characters). An exact replay returns 200 with the
existing draft; a conflicting body returns 409. List pages contain at most 20 drafts. Detail
returns at most 20 items per page; item replacement needs `If-Match` with the current revision
and returns 409 on a stale revision. Successful responses expose the server-computed item count,
total minor units, revision and timestamps as specified in `openapi.yaml`.

## Restriction reasons

An account, card or shared access shows a reason only when it is the customer's own action or a plain lifecycle state. `standing.reason` is `ACCOUNT_PENDING_ACTIVATION`, `ACCOUNT_DORMANT`, `ACCOUNT_CLOSED` or `ACCOUNT_FROZEN`. `blockedReason` is `LOST_OR_STOLEN`, `CUSTOMER_REQUEST` or null. `closedReason` is `SINGLE_USE_CONSUMED`, `VALIDITY_EXPIRED`, `LOST_OR_STOLEN`, `CUSTOMER_CANCEL`, `Revoked by grantor`, `Withdrawn by the customer in the app` or null. When there is no reason, the client asks the customer to contact the bank. A card carries only the fields listed in the `Card` schema; `blockedAt` is present only together with `blockedReason`.

The edge replaces an unreadable or scalar restriction response with `{}` and keeps the original HTTP status.

## Error model

The edge returns small JSON error envelopes of the shape `{"error":"…"}` it generates itself, and otherwise **passes the upstream status and body through unchanged**.

| HTTP | When |
|---|---|
| 400 | malformed/incomplete body, bad currency / debtor IBAN / creditor account, unsupported statement format |
| 401 | missing / invalid customer token (Quarkus OIDC challenge) |
| 403 | account/debtor not owned by the caller, `partyId` mismatch, missing `party_id`/`sub` claim |
| 403 | `{"error":"…","code":"SERVICE_NOT_AVAILABLE"}` on any route — the party of the session is closed; sign out, do not retry |
| 404 | route not in the allow-list; party not found on `POST /onboarding/account` |
| 422 | `POST /onboarding/account` — KYC not approved (party status ≠ `ACTIVE`) |
| 502 | upstream transport failure (`{"error":"upstream unavailable"}`) or party-service returned no id on onboarding |
| *passthrough* | any other status/body returned verbatim from the upstream service |

On the payment, transfer and loan routes an amount may be a JSON number or a decimal string, with at most 30 characters, 15 integer digits and 14 fractional digits. Anything else is a `400`, before any upstream write or SCA. A SWIFT payment and a pocket exchange use the currency's own number of decimals (EUR 2, JPY 0, KWD 3): an unknown currency or a non-zero digit beyond them is also a `400`.

## Events

**None.** The edge is a stateless proxy — it owns no outbox and publishes no domain events. Audit-relevant events are emitted by the upstream services it calls (account, payment, sca, party).

It does publish customer-audit and telemetry records, described in `openbank-contracts/openbank-customer-edge/asyncapi.yaml`. The customer audit events (`openbank.customer.audit`) are a FLAT body, described by the `AuditEvent` schema, with a producer-minted `eventId`. The credit-funnel, onboarding-funnel and feedback streams use their own envelopes (`CreditFunnelEnvelope`, `OnboardingFunnelEnvelope`, `FeedbackEnvelope`, built on `AnalyticsEnvelope`). `EdgeAsyncApiPublisherSchemaTest` enforces that every AsyncAPI message validates against the schema it references when the real publisher emits it.

## Versioning

- **Customer API version in URL** (`/customer/v1`). The OpenAPI `info.version` (`1.88.0`) is the API-contract axis (ADR-0048), independent of the release `version.txt` (`0.9.0`).
- Upstream calls target each service's own `/api/v1`.
- **OpenAPI diff** in CI guards against breaking changes without a contract bump.

## Public mobile status copy

`GET /customer/v1/app-copy` is anonymous and returns only `{version, messages}` projected from the published customer communication style. It exposes no customer information or internal persona instructions. Successful published responses are cacheable for 60 seconds. An absent or retired publication returns version zero and an empty map, explicitly clearing client overrides.

The communication upstream is supplied through `COMMUNICATION_SERVICE_URL` at runtime. A missing configuration or unavailable upstream returns 503; an invalid upstream document returns 502. Clients retain validated cached or bundled copy on either error and must not delay startup waiting for this optional request. The upstream read uses the edge service identity without a customer party header.

## Supported app versions

`GET /customer/v1/app/version-policy` is anonymous. The app calls it before sign-in to learn whether its version is still supported. It returns the same answer to every caller, takes no parameter and calls no upstream. Call it without a token: a session of a closed party gets 403 here as on every route. Responses are cacheable for five minutes.

```json
{"ios": {"minimumVersion": "1.4.0", "latestVersion": "1.10.2", "storeUrl": "https://apps.example/openbank"}, "android": {}}
```

The app compares `minimumVersion` with its own marketing version, part by part as numbers, and blocks only when its own is lower. An absent field means no requirement. The app must stay usable when the call fails or the answer is unreadable. Without configuration both platforms are empty. How to raise a minimum: [Operations](05-operations.en.md#raising-the-minimum-app-version).

## Customer pension API (ADR-0334 S6)

`CustomerPensionResource` serves `/customer/v1/pension` and requires `ROLE_CUSTOMER` plus the declared authorization action. The authenticated party is relayed to pension-service; contract operations first verify `participantPartyId`, returning 404 for an absent or foreign contract. Application reads also conceal upstream 403 as 404.

- `GET /products` projects catalog retirement offerings; `POST /simulations` returns an illustrative projection, without binding a contract. Simulations use a fresh upstream key.
- `POST /applications` and `POST /transfers-in` start onboarding. Birth date and residency come from the party record; an incomplete profile returns 422 `PARTY_PROFILE_INCOMPLETE`.
- Opening an application takes no provider from the app: the edge supplies the deployment's configured provider legal entity (`OPENBANK_EDGE_PENSION_PROVIDER_ENTITY_ID`, which must equal pension-service's own) alongside the birth date and residency it reads from the party record. A `providerEntityId` sent by the app is ignored. When none is configured, both application and transfer-in creation return the documented JSON `error` and `code` fields with 503 `PENSION_PROVIDER_NOT_CONFIGURED` before anything goes upstream.
- Applications expose detail, recommendation, questionnaire, strategy selection, KID acceptance, signing and withdrawal. Signing forwards the challenge to pension-service, which consumes it against the application evidence.
- Contracts expose detail, pause/resume, strategy election, payment reference, contribution mandates (set-up and cancel) and tax summary (which carries the state-contribution status per tax year).
- `CustomerPensionChangeResource` adds the follow-up flows of `docs/ux/pension-client-flows.md` (pension-service API 1.2.0): the questionnaire (question set, draft, profile, warnings and their acknowledgement), contribution-schedule and beneficiary preview and change, annual and payout statements, payout eligibility, and annuity offers, selection and cancellation.
- Exit operations expose termination quotes/notices/signing and payout quotes/status/confirmation. `PUT /contracts/{contractId}/payouts/{payoutId}/account` forwards the SCA challenge for a held account change; pension-service decides when that change becomes effective.

Pension mutations carrying an `Idempotency-Key` parameter require a nonblank caller key: they reject an absent key rather than generating a replacement. SCA-protected routes require the challenge header declared in OpenAPI. Document-bound operations (application signing, exit, strategy change, mandate set-up and cancel, schedule and beneficiary changes, annuity selection and cancellation) forward the challenge without consuming it in edge; pension-service spends it against the document it signs. Without a challenge these answer 403 `SCA_REQUIRED` with the exact `pension-<operation>:<hash>` linking to raise, read from the preview or annuity purchase where pension-service issues the hash. Pause/resume and withdrawal consume the challenge in edge under the `pension.<operation>:` namespace. Reads of transfers (`GET /pension/transfers` and the transfer detail) answer an upstream 403 with 403 `PENSION_ACCESS_DENIED` (access to the pension information was denied); a read carries no challenge or debit account, so it never returns `PENSION_CHANGE_REFUSED`, and other upstream refusals are projected as before. Upstream refusals the app must act on (`REASSESSMENT_REQUIRED`, `WARNINGS_REQUIRED`, `STRATEGY_NOT_PERMITTED`, `INCONSISTENT_ANSWERS`) are projected field by field; any other upstream body is withheld.

These are implemented routes, not evidence that the upstream services are deployed. Pension-service and pension-fund-service rollout prerequisites and remaining collaborator stubs are tracked in #12350 and their PRs; illustrative projections are not guarantees of investment returns.

## Upstream URL path validation

Currency codes must contain three uppercase ASCII letters; country codes contain two ASCII letters with case preserved. Saved-payee identifiers accept 1–34 ASCII letters or digits without a checksum requirement, so existing saved values remain removable. The edge reconstructs accepted values from its own alphabet before building upstream URLs. Invalid values return HTTP 400 and are never included in an upstream URL.

### Pension questionnaire drafts

The draft body contains an `answers` object with at most 100 question/option pairs.
Question ids and option codes must each contain 1–64 ASCII letters, digits, underscores,
periods or hyphens; option values must be strings. Free text, arrays and numeric
answers are rejected rather than forwarded as scored answers. The edge rebuilds
the outgoing body from the accepted fields and preserves the submitted answer order.

## Notification page contract

`GET /notifications` returns `{ items, total, unreadCount, page, size }` (`PersonalNotificationPage`). The edge always forwards the token party to notification-service, so `total` and `unreadCount` cover that party's whole history (never negative) rather than the returned page, and `unreadCount` is never null here, unlike the unscoped operator list upstream. `limit` is clamped to 1–100 (default 20) and `page` to 0 or more before the upstream call; `size` echoes the applied limit. Items are metadata only: the rendered body is never returned, and `subject`, `sentAt`, `visibleAt`, `readAt` and `templateRevision` may be null.

## Reconcile a domestic submission after a timeout

Send `POST /customer/v1/domestic-payments/submissions/lookup` with the original
`Idempotency-Key` header and a JSON body containing `debtorAccountId`. Use the same
`X-Acting-For` context if the original payment was submitted for a company. For a delegated
account, supply the original CZK `amount` when several grants cover the account.

`FOUND` contains the durable `paymentId` and current `status`. `UNKNOWN` means the
edge could not establish the original instruction. Keep the pending warning and never start a
new payment from this result. This lookup consumes no SCA and sends no payment.

For a company payment held for co-signature, send `POST /customer/v1/domestic-payments/submissions/approval-lookup`
with the same key, debit account, business profile and original amount. The lookup returns the
original approval ID and current status when the receipt exists. A domestic approval stays
`APPROVED` while the rail result is uncertain. `RELEASED` includes a recorded payment ID or one
read from the persisted rail instruction for the same debit authority, approval ID and original key.
This confirms receipt of the instruction by the rail. Settlement is a separate payment status.

For a new company instruction, the key durably binds its debit authority, frozen payload, and
dispatch mode before SCA. The exact decimal amount is retained from JSON input through approval
and dispatch. A different payload or authority, or a policy that no longer permits the
bound mode, produces `409`. Use the lookup endpoints after a timeout.

## Payment symbols (#16748)

`variableSymbol` and `specificSymbol` must be 1-10 ASCII digits and `constantSymbol` 1-4 (libs-domain `CzechPaymentSymbol`; KS matches the domestic-payment column); a blank value counts as absent. Anything else is refused with 400 before the request goes further.

## In-app approval of MCP payment proposals (ADR-0383 D6)

A connected MCP client can only propose a payment; the customer decides in the app. The routes are `GET /mcp-proposals`, `GET /mcp-proposals/{id}`, `POST /mcp-proposals/{id}/reject` and `POST /mcp-proposals/{id}/approve`. They answer only to the customer's own app session (`azp` `openbank-app`, no `act`); anything else gets 403. Proposals are read from delegation-service by the token party, and a store outage is a 503, never "not found".

`approve` takes `{ "payloadSha256" }` (64 hex characters) and the `X-SCA-Challenge-Id` header. Before any challenge is spent the edge recomputes the canonical SHA-256 from the stored instruction and refuses with 409 when the proposal is not `PENDING` (or `APPROVED` with no payment yet), is expired, is malformed, has an invalid stored hash, or the supplied hash differs. The debtor account must belong to the customer.

The SCA challenge must be an approval challenge whose dynamic linking covers amount, currency and payee plus `approvalRequestId` (`mcp-proposal:<id>`) and `payloadSha256`; no SCA exemption applies. Order: challenge consumed, then the store's approve, then the payment is created as the customer's own domestic or SEPA payment built only from the stored instruction. The payment `Idempotency-Key` is `mcp-proposal-<id>`, so a retry after a failed payment (fresh SCA required) replays and never pays twice. A created payment is then recorded on the proposal as executed.

Audit events: `CUSTOMER_MCP_PROPOSAL_APPROVED` once the store approved, `CUSTOMER_MCP_PROPOSAL_EXECUTION_UNRECORDED` when the payment exists but the store did not record the execution (the proposal still reads `APPROVED` until reconciled), and `CUSTOMER_MCP_PROPOSAL_REFUSED` for a refused approval.

## MCP connection approval

With the customer connect feature enabled, a personal first-party app session can read a
pending connection review, select eligible owned accounts, list active connections, and
revoke an owned connection. The review supplies the approved capability options and the
selection is forwarded to Delegation over its internal authenticated route. Revocation
uses the connection ID as the idempotency key across the Edge and Delegation boundary.

The MCP connection request endpoints with the `-v2` suffix also return hosted approval requests. A hosted request without a DPoP key carries `parBinding: confidential_client`. The original request endpoints retain the DPoP response and selection behavior for existing app versions. Both variants enforce the authenticated customer's party ID.

## Native passkey for MCP Connect V2

The first-party app claims an opaque handoff at
`POST /mcp/connect-requests-v2/native-handoff/claim`. After the account selection is fixed,
`POST /mcp/connect-requests-v2/{requestRef}/native-passkey/begin` returns a short-lived
WebAuthn challenge. Completing it at the matching `/native-passkey/complete` endpoint records
the verified step in the bank authority and returns 204. The app still completes its separate
SCA confirmation. Native Connect is disabled by default.

When Native Connect is enabled, a customer's own native app session can list their
connections at `GET /mcp/connections` and revoke one at `POST /mcp/connections/{connectionId}/revoke`.
Edge derives the party from the authenticated app session. Delegation checks that the connection
belongs to that party. A successful revocation returns 204, and a connection outside that party's
scope returns 404. The same connection ID remains the idempotency key on retries.

Each listed connection also carries the optional `clientName` (the display name captured when it
was granted) and `lastUsedAtEpochSecond` (its last tool call, up to about 5 minutes stale); both
are null when unknown. `GET /mcp/connections/{connectionId}/activity?limit=&cursor=` returns the
connection's recent tool calls, newest first: tool, capability, outcome
(`ALLOWED`/`DENIED`/`FAILED`/`PROPOSED`) and time, never arguments or results. `limit` is 1-100
(default 50) and `cursor` is the previous page's `nextCursor`; an invalid value is a 400 before
any upstream call. A connection that is unknown or belongs to another party is 404, and an
unavailable or malformed upstream answer is 503. Only the customer's own app session may call it.

### Native review of assistant payment drafts

The native OpenBank app can open an assistant payment proposal for the signed-in account owner. Customer Edge checks the native client audience and account ownership before admitting review. Czech domestic and SEPA instruction preparation is shared with the ordinary app payment flow. Approval and transaction-linked SCA use the existing app flow.

### Assistant draft for an own-account transfer

The native approval path checks both accounts against the signed-in customer and verifies the stored proposal hash. Its SCA challenge binds the destination IBAN, amount, currency and proposal hash. The hash binds both account IDs. Once the challenge is consumed, Customer Edge submits the usual transfer instruction using the proposal ID as its idempotency key.

## Delegation acceptance for an organization

The edge forwards the active profile as the grantee and the authenticated
human as the accepting actor. For an organization, delegation-service verifies
the human's sole mandate before consuming their acceptance challenge.

## Assistant limits (ADR-0400)

`/customer/v1/mcp/grants/{grantId}/spending-mandate` (GET, PUT, DELETE) and
`/customer/v1/mcp/grants/{grantId}/validity` (PUT) let the customer read and change the spending
mandate of one connected assistant's access to one account, and end that access earlier. Personal
app session only. Lowering a limit needs no SCA; creating a first mandate, raising or removing one
needs an SCA challenge whose dynamic linking covers `mcp-mandate:` + the new mandate's
`mandateSha256`, which delegation-service consumes.

## Payee directory account lookup

`POST /customer/v1/directory/payee` picks the account a contact payment lands on from
account-service's account list for the payee. That list is a paged object (`data` plus
`pagination`); a bare array and an `items` envelope are read the same way, so a change of
envelope upstream cannot silently turn every lookup into "no payee for that number".

### Statutory delegation collection

A customer uses the verified company profile for
`/customer/v1/delegations/statutory-operations`. The edge forwards the resolved company and
authenticated human separately. It creates a device approval from the current frozen operation
after the customer reads the terms. The app supplies its own idempotency keys for starting a
collection or device approval. The edge serves these responses with `Cache-Control: no-store`.

### Company payment to a nearby payee or a contact

The customer sees and signs a masked account. customer-edge resolves the account from its payment session, freezes the full account in the approval request and tells delegation-service that it did so (`creditorFromPaymentSession`).

## Payee verification in SEPA payments (#15759)

With `openbank.edge.payee-verification.enforce` on (default off), `POST /sepa-payments`, `POST /sepa-instant` and
the approval of a SEPA proposal verify the payee before anything is authorised:

1. Without a match the answer is `409 PAYEE_CONFIRMATION_REQUIRED` with `payeeVerification.outcome`. Show it. If the
   customer continues, send that outcome as `payeeConfirmation`.
2. Raise an APPROVAL challenge over the returned `scaLinking` together with amount, currency and creditor, and repeat
   the call with it. A match skips step 1; `403 SCA_REQUIRED` then carries the `scaLinking`.

The edge checks again on every call. If the result changed, the confirmation and the challenge no longer count.
`not_verifiable` and `unavailable` never mean that the name matches.

## Signing a standing order or a direct-debit mandate (#15759)

With `openbank.edge.recurring-sca.enforce` on (default off), `POST /standing-orders` and `POST /sdd/mandates` need the
customer's signature also when the instruction is created directly: for a person, and for a company that needs one
signature. A replacement (`replacesStandingOrderId`) is signed like a new order.

An order to the same customer's own account needs no signature, as a transfer between own accounts does not. The edge
asks account-service who owns the payee's IBAN; without a clear answer the signature is needed. A mandate always is
signed.

1. Send the request. `403 SCA_REQUIRED` means that nothing was created.
2. Raise a PAYMENT_INITIATION challenge. For an order it covers the amount in major units (`1500.00`), the currency and
   the creditor IBAN. For a mandate it covers only the creditor identifier.
3. Repeat the request with `X-SCA-Challenge-Id`. `403 SCA_REJECTED` means the challenge belongs to someone else, covers
   something else, or was already used.

A challenge is spent once. If the answer to step 3 was lost, load the list first. For an order, sign again and keep the
same `Idempotency-Key`: the original order is returned. A mandate has no such key.

## Net worth sources

`GET /customer/v1/net-worth` reads cash from account-service (the caller's first 50 accounts; more mark the
branch `truncated`) and `bookedAmount` of every balance-service pocket. A figure that cannot be read makes its
branch `UNAVAILABLE`, never zero.

Loans count with `outstandingPrincipal` from lending-service, in the loan's own currency and without interest. A
loan that owes nothing is not listed. If lending-service cannot state the amount, as for a written-off loan,
`LOANS` is `UNAVAILABLE` and `totals.complete` is `false`.

## Business factoring receivables

Access is closed until the bank verifies the seller relationship and grants
`business.factoring.read` to the person acting for that business. Use a direct customer
session and send exactly one `X-Acting-For` header with the business UUID. The edge
checks the current mandate on both reads. It derives both downstream identities from
the verified session and mandate.

The bank grants access through `FACTORING_READ_GRANTS`, a comma-separated list of
`person:company` UUID pairs. It comes from a Secret because it identifies customers. An empty
list keeps the routes closed with 403, and so does a missing `FACTORING_SERVICE_URL`.
Factoring-service holds its own grant and checks the company again with KYB. Restart
the pods after changing the list.

- `GET /customer/v1/business/factoring/receivables` lists up to 20 invoices by due date
  and then by ID. Start at offset 0. While `hasMore` is true, add 20 to `offset`
  for the next page. The largest accepted offset is 100000.
- `GET /customer/v1/business/factoring/receivables/{id}/estimate` uses an ID from
  that business's list. A missing invoice and one outside the verified facility both
  return 404. When `available` is false, show no amounts. Otherwise, present the CZK
  advance, fee and conditional reserve release as an illustration only.

Do not cache either response. The estimate grants no approval and reserves no funds.
