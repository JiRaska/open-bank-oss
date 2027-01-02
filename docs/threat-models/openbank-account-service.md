<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — account-service

- **Date:** 2026-12-10
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). Money-path bounded context.
- **Service ADR:** see `docs/adr/` (account lifecycle); platform controls per ADR-0029/0030/0034.

## 1. Scope & purpose

BIAN-aligned account lifecycle: open / query / freeze / unfreeze / close, IBAN allocation,
multi-currency pockets. Source of truth for account *identity and state* (not balances —
that is balance-service).

### Sandbox transfer fixture onboarding (ADR-0252)

The sandbox Account Rollout imports an optional fixture party UUID from the GitOps-managed
`journey-synthetic-transfer-account-scope` ExternalSecret in the Accounts namespace. It projects
`party_id` from the independently owner-provisioned OpenBao `synthetic-transfer/service-binding`
entry. A trusted sandbox fixture operator assigns the UUID before Party creation or activation
and verifies that the ready Account replica uses the same value. The comparison only suppresses
the onboarding bonus and its notification for that party. Account creation, activation and
authorization follow the existing paths. An absent value preserves the existing bonus behavior,
so a missing or stale binding must stop fixture provisioning. To remove the fixture, consume its
onboarding events before removing the binding.

### Currency-specific balance reads (ADR-0374)

The existing Account read permission and customer ownership check run before a requested
currency can select an active pocket on the same account. The query accepts an ISO currency,
not a pocket or owner identifier. Missing pockets fail closed and the response identifies the
same account and selected currency. A caller that omits the query retains the primary balance
behavior.

## 2. Data flow (DFD)

```
[Operator/Admin UI] --OIDC--> (REST /api/v1/accounts*) --> [account-service] --> [(Postgres: accounts, account_pockets)]
                                                                |
                                                                +--> [(account_outbox)] --outbox--> [Kafka account events]
                                                                |
                                                                +--> [sanctions-service] (OIDC M2M, sync, ADR-0032)
                                                                |
                                                                +--> [product-catalog] (OIDC M2M read, sync, fail-open, ADR-0158)
[analytics-sink INITIAL_LOAD] --OIDC M2M read--> (GET /api/v1/accounts/active) --> [account-service]
[Kafka party events] --in--> [account-service PartyEventConsumer] --activate--> [account-service]
                                                                |
                                                                +--M2M client_credentials (ROLE_OPERATOR)--> [transaction-service POST /api/v1/transactions]   (welcome bonus, sandbox-only)
[legal-process-service (four-eyes confirmed, outbox relay)] --publish--> [Kafka openbank.restriction.snapshots]
                                                                |
                                                                v
                                      [account-service AccountRestrictionConsumer]
                                                                |
                                      +-------------------------+-------------------------+
                                      |                                                   |
                                      v                                                   v
             [(Postgres: account_restriction_projection,      [(Postgres: account_restriction_source_failure)]
                         account_restriction_watermark)]                    |
                                      |                                     +--conflict/retry-exhausted NACK-->
                                      v                                     [Kafka openbank.dlq.account.restriction-snapshots-in]
                         [fail-closed AccountStanding read model]
```

- **External entities:** operators/admins (human, OIDC via Keycloak), downstream consumers of account events, party-service (event source), legal-operations snapshot publishers and separately authorized DLQ/forensic operators.
- **Trust boundaries:** UI↔service (mTLS + OIDC + OPA authz, ADR-0034); service↔Postgres; service↔Kafka (outbox + party-events-in); **legal-operations↔Kafka `openbank.restriction.snapshots`↔account-service** (external compacted read-model input; Kafka mTLS and topic ACLs authenticate transport/publisher but do not make payload content trustworthy); **account-service↔Kafka `openbank.dlq.account.restriction-snapshots-in`↔authorized forensic tooling** (sensitive failed records leave the normal consumer path; DLQ Read/Write ACLs and the two-person recovery procedure govern re-entry); **analytics-sink↔account-service (INBOUND M2M read, new — the ADR-0143 fleet sweep `GET /api/v1/accounts/active`)**; **service↔transaction-service (outbound M2M, new — welcome-bonus grant)**; **account-service↔sanctions-service** (new, OIDC M2M, ADR-0032 §C); **account-service↔product-catalog** (OIDC M2M read, ADR-0158 — fail-**open**, a deliberately different posture from the sanctions gate: an unreachable product catalogue is reference-data unavailability, not a compliance risk, and must never block account opening).
- **Assets:** account identity, IBAN, freeze/closure state, ownership linkage, **the oidc-client M2M secret** (grants ROLE_OPERATOR on the money path); **restriction scope, disposition, legal kind, representation reference and tipping-off classification**; **projection revision/content hash and proof-of-absence watermark integrity**; **exact source-failure barriers and DLQ payloads**, whose unauthorized deletion or replay could convert an unproven restriction state into an unrestricted money-path answer.

## 3. Authn/Authz

- Mutating endpoints: `@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")`. Read/info: `@PermitAll`.
- Centralized policy via OPA sidecar (ADR-0034, advisory→enforce).
- Four-eyes approval-decide endpoint: same role set as the gated action, plus a domain-level
  segregation-of-duties check (checker id != maker id) — see §4a.

### GSFT deposit roster (issue #15356)

`tax-reporting-service` calls `GET /api/v1/accounts/reporting/deposits` as its named OIDC
service account. The endpoint requires `ROLE_API`, checks the verified client identity in
application code and declares the same caller in OPA. A generic machine role, a human role,
or a matching display name alone does not grant the roster. The response contains account and
party identifiers, account number, type and currency. It omits balances and holder details
and sends `Cache-Control: no-store`.

Each page uses the same Czech reporting day and an immutable account-ID cursor. The query
uses opening and closure timestamps, and stops the report when a closed record has no
closure timestamp. This is the account roster source. Eligibility, balance, FX and verified
holder facts remain separate data sources for the GSFT completeness checks.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Caller impersonates operator | OIDC bearer + mTLS; no anonymous mutation |
| **T**ampering | Forced freeze/close, IBAN reassignment | RBAC on all mutations; state-machine guards; DB constraints; audit trail |
| **T**ampering | Open an account in a currency incompatible with its selected product | Confirmed catalog product responses are checked server-side for product identity and currency. A missing product rejects the request; an unavailable catalog stays explicitly fail-open as reference-data unavailability, with skipped validation logged. |
| **T**ampering | Reuse an `Idempotency-Key` with a different opening request so the first account is replayed for the second (#10916) | Key bound to a request fingerprint (method + path + canonical body, `RequestFingerprints`) and claimed atomically in Redis before the use case runs; mismatch refused 409 `IDEMPOTENCY_KEY_REUSED`, concurrent duplicate 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`, nothing opened. Durable second check: `account_idempotency.request_hash` (V30) refuses a reused key after the Redis record expired. Keys stored before this change (and onboarding opens, which carry no HTTP fingerprint) still replay by key alone |
| **R**epudiation | Operator denies freezing an account | AuditEvent per lifecycle transition (immutable, ADR audit) |
| **I**nfo disclosure | IBAN / account enumeration via `/iban/{iban}` | AuthZ on lookup; rate limiting at gateway; no PII in IBAN response beyond need |
| **I**nfo disclosure / **IDOR** | Customer reads another party's account/balance via a guessed id (reads are gated by role, not ownership; the edge calls with a ROLE_OPERATOR M2M token) | Primary control is at the customer-edge (resolves ownership before proxying, finding A1). **Defense-in-depth here:** when a call carries `X-Customer-Party-Id` the read must belong to that party, else 404 (no existence oracle) — catches an edge bug/new route that forwards the header but skips its own check. Operator/service reads (no header) unaffected. |
| **I**nfo disclosure | Domain metrics leak PII / enable per-customer inference via high-cardinality labels | `DomainMetrics` low-cardinality contract (ADR-0077): `openbank.accounts.created` tagged only by `product_type` (closed `AccountType` enum) + `currency`; `openbank.accounts.closed` adds a `reason` **normalized to a closed set** (`customer_request`/`regulatory`/`fraud`/`inactivity`/`unspecified`/`other`) — the operator-supplied free-text reason never becomes a label; outbox-backlog gauge tagged only by `service`. Never an account id, IBAN, party id, or balance. Counters increment only after the commit + publish. `/q/metrics` is cluster-internal |
| **I**nfo disclosure | Authorization-id enumeration via the revoke route: `DELETE /api/v1/accounts/{accountId}/authorizations/{authorizationId}` distinguishing "this id exists on another account" from "this id does not exist" | `AuthorizationNotFoundExceptionMapper` and `AuthorizationNotOnAccountExceptionMapper` both answer 404 with a byte-identical `AUTHORIZATION_NOT_FOUND` body, so an operator scoped to one account gets no existence oracle over ids on accounts they do not hold. The distinction is kept in a WARN log, not on the wire. Same posture as the `X-Customer-Party-Id` row above. |
| **S**poofing / **E**oP | Forged or replayed `PARTY_CREATED`, or a party-ACTIVE event (`KYC_STATUS_CHANGED` / `PARTY_UPDATED`), for a COMPANY / SOLE_TRADER causes an unreviewed automatic business account | Only party-service publishes `openbank.party.events` (Kafka mTLS + KafkaUser ACLs); opening is **flag-gated default-OFF** (`openbank.account.onboarding.open-business-accounts`, sandbox only) so production keeps operator opening; the account opens `PENDING_ACTIVATION` (no debit/credit) and activates only when party-service's KYC+AML two-key gate flips the party ACTIVE; idempotent per party (`onboarding-business-account-<partyId>` + existing-CURRENT check) so a replay opens nothing; TRUST and unknown types are never opened; no savings account and no welcome bonus for business accounts |
| **S**poofing / **T**ampering | A publisher or broker-side attacker injects a forged, malformed or undeclared restriction snapshot to alter debit standing or permanently deny proof of absence | Only the legal-operations publisher has source-topic Write and account-service has Read via Kafka mTLS/KafkaUser ACLs. Transport identity is not payload validation: strict schema version 1 rejects unknown fields, missing/invalid required values and unsupported enums. Exact broker `(topic, partition, offset)` is durably barriered before malformed settlement or conflict DLQ; the read model stays UNKNOWN rather than inferring UNRESTRICTED. Source repair and replay require legal-operations authorization and forensic comparison with the authoritative restriction. |
| **T**ampering / **R**epudiation | Conflicting content reuses a restriction identity/revision, stale data overwrites a release, or an operator silently edits the projection/watermark | Per-restriction advisory locking plus `RevisionGuard` atomically distinguishes APPLY, DUPLICATE, STALE and CONFLICT; duplicate/stale records cannot move restriction content backward, and conflicting content creates a durable source-failure barrier before DLQ. Snapshot and watermark updates share one transaction. Direct projection/watermark edits are prohibited by the recovery runbook; source-owner correction, revision/content-hash comparison and two-person closure provide the audit trail. |
| **I**nfo disclosure | Restriction scopes, legal process metadata, tipping-off class or DLQ payloads leak through standing reads, logs or broad forensic access | Standing exposes only the minimum restriction outcome and additive reason required by the API, never internal restriction identifiers; payload parse failures log exception class, not payload or legal reason. PostgreSQL, source/DLQ Kafka ACLs and authorized forensic tooling restrict stored snapshots and failed records. Tipping-off-classified material stays out of ordinary tickets, chat and logs; recovery records identities, evidence references and approvals without copying sensitive payloads. |
| **D**oS | Failure-store outage prevents durable barrier writes, or one permanent malformed/conflicting offset leaves all restriction standing UNKNOWN indefinitely | Before the barrier exists the consumer neither ACKs nor NACKs and retries with capped exponential backoff while preserving cancellation. After a durable failure, any barrier row intentionally blocks global proof of absence even when every partition is caught up. Alert as a fail-closed availability incident; use the authorized DLQ inspection → source repair → controlled replay → all-partition verification → exact-row closure procedure. No automatic expiry, global clear or manual offset commit is permitted. |
| **E**oP / **T**ampering | An operator deletes failure rows or replays DLQ data without proving reconciliation, manufacturing an unrestricted answer | No runtime unbarrier endpoint exists. Kafka Admin/DLQ and database access are separately authorized; money-path recovery requires two independent approvers and immutable audit evidence. The only permitted closure is a transactional SQL `DELETE ... RETURNING` for the exact reconciled `(topic, partition, offset)`, after source repair, normal-path replay and stable all-partition coverage. `TRUNCATE`, blanket deletion and premature global unbarriering are explicitly prohibited. |
| **D**oS | Mass open/close churn | Gateway rate limits; outbox decouples event load |
| **E**oP | Viewer escalates to freeze/close | Distinct roles; OPA enforce; deny-by-default |
| **S**poofing / **E**oP (M2M) | Compromise of the `oidc-client` secret → mint a ROLE_OPERATOR token → inject arbitrary transactions via transaction-service `POST /api/v1/transactions` | Secret held only in a K8s Secret (ExternalSecret from Vault), never in image/git; rotatable; least-privilege client (`openbank-services`); welcome-bonus call is **flag-gated default-OFF** and **sandbox-only**. Residual: transaction-service does not currently distinguish caller identity beyond the role — accepted residual risk in sandbox (see §5) |

## 4a. Four-eyes approval (ADR-0155) — STRIDE supplement

`POST /{accountId}/freeze` (`account.freeze`) is a money-path action OPA (`rest.rego`) can flag
`four_eyes_required`. New endpoint `PATCH /api/v1/accounts/approvals/{id}` lets a DIFFERENT
operator decide the resulting `PendingApproval`; the maker retries `POST /{accountId}/freeze`
with an `X-Approval-Id` header. **`authz.four-eyes.enforce` stays `false` in this PR** — the
`ApprovalStore`/endpoint are wired (mirroring the sepa-payment pilot, issue #413), but blocking
is a deliberate follow-up flip, not bundled here (see ADR-0155).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` + OPA `@Authorize(action="account.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own freeze request (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer, and `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real person |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different request | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding |
| **R**epudiation | No record of who approved a gated freeze | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself (Redis, TTL-bounded — see ADR-0155 Negative consequences: not yet a permanent audit trail) |
| **R**epudiation / **S**poofing | A display name or legacy approval is presented as proof that its maker was human or an AI agent | `makerActorKind` is captured when the authenticated request creates the approval, not inferred by Admin UI from `makerId`. A service-account caller remains `SERVICE_ACCOUNT`; the delegated savings-proposal path records `CUSTOMER_PARTY` because its party id alone does not prove a human session. Existing Redis records without provenance read as `UNKNOWN`. This field is informational and never changes the maker-checker id comparison or approval decision. |
| **I**nfo disclosure | Approval id enumeration reveals account/action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a random id (`RedisApprovalStore`, not sequential) |
| **D**oS | Flooding `POST /{accountId}/freeze` to exhaust Redis with pending approvals | Bounded by the same rate-limit/idempotency controls as the gated endpoint itself; each `PendingApproval` is TTL-bounded (86400s) so abandoned records expire |

**DFD update:** adds `Operator (checker) → PATCH /api/v1/accounts/approvals/{id} → Redis (approval:*)`
alongside the existing `POST /{accountId}/freeze` edge; the maker's retry reuses the existing DFD edge.
**Risk class:** integrity (segregation of duties) + confidentiality (approval record scope).
**Rollback:** `authz.four-eyes.enforce=false` (default) — the endpoint and store exist but do
not change any existing request's outcome until explicitly flipped.

## 5. Residual risks / assumptions

- Relies on Keycloak realm integrity and OPA policy correctness.
- **Restriction recovery depends on controls outside this service:** legal-operations retains an
  authoritative, auditable source from which a complete corrected revision can be issued; source and
  DLQ topics, KafkaUser ACLs and retention preserve forensic evidence; authorized operators can
  enumerate every source partition and compare committed/end offsets. A successful projection retry
  does not close a durable failure row. Recovery remains fail-closed until the source is repaired,
  normal-path replay and all-partition coverage are proven, and two independently authorized people
  approve deletion of exactly the reconciled barrier. There is deliberately no automatic/global
  unbarrier operation.
- **Restriction rollback is not recovery:** stop snapshot consumers and standing projection readers
  before reverting the image, and preserve projection, watermark, failure and DLQ records for
  reconciliation. V41/V42 are additive; dropping them is a separate authorized action, never an
  emergency rollback shortcut. Restoring an old image neither removes a permanent UNKNOWN barrier
  nor proves absence; unrestricted reads must not be re-enabled until reconciliation completes.
- Freeze now has the four-eyes *mechanism* wired (§4a) but not enforced (`authz.four-eyes.enforce=false`);
  close remains single-actor — a candidate for a follow-up rollout under issue #413.
- **`closeAccount`'s balance guard (2026-08-16 entry below) is best-effort, not a guarantee:**
  (a) the balance check and the close persist are not atomic, so money settling in that window
  still lands on a closed account; (b) it only sees currently-booked/reserved balance, not money
  already in flight (a future-dated transfer reads as zero and still executes later). Closing (a)
  needs a lock spanning balance-service and this service, or a saga; closing (b) needs a check
  against every service that can schedule a future credit (standing-order-service, sepa-instant,
  domestic-payment). Neither exists yet — tracked as a follow-up, not blocking this change since
  it is a strict improvement over the prior state of no guard at all.

## 6. Change log

- **2026-12-10** — **External legal-restriction read model and permanent source-failure barrier
  (#18548, ADR-0397 D2).** `restriction-snapshots-in` consumes the external compacted
  `openbank.restriction.snapshots` topic into V41 projection/watermark tables; malformed,
  conflicting and retry-exhausted records add V42 exact-offset barriers and, where applicable, enter
  `openbank.dlq.account.restriction-snapshots-in`. The new trust boundaries, sensitive
  projection/failure/DLQ assets and spoofing, tampering, disclosure, repudiation, availability and
  privilege-escalation risks are modeled above. Strict schema/unknown-field checks, revision and
  content-conflict handling, durable-before-settlement barriers, stable all-partition coverage and
  permanent UNKNOWN prevent an unproven absence from becoming UNRESTRICTED. Recovery requires
  authorized forensics, source-owner repair, controlled normal-path replay, all-partition proof and
  two-person closure of only the processed barrier. Rollback stops consumers/readers and preserves
  evidence; it is not a barrier-clearing operation. The concrete manual SQL and audit procedure is
  in `openbank-account-service/src/main/resources/docs/07-resilience-bounds.en.md`.
- **2026-10-29** — **Party identity is separate from the per-attempt screening key (#11694).**
  Account opening now sends `partyId` as `subjectId` while retaining
  `account-open:<partyId>:<idempotencyKey>` only as the attempt's replay key. This lets a new
  attempt use a valid compliance clearance without reusing a stale `CLEAR`. sanctions-service
  still freshly screens every new key: its 90-day `WHITELISTED` clearance covers only exactly the
  same subject attributes and reviewed match identities, so a changed subject, expired decision or
  new uncovered hit remains blocking. Identical account idempotency keys retain the existing
  replay contract. **Tampering/elevation:** the caller cannot borrow another party's clearance by
  copying its screening key; the explicit party binding and sanctions-service's exact-subject
  comparison are the control. No new endpoint, privilege or trust boundary. Rollback: revert both
  services together; do not deploy an account writer that sends `subjectId` ahead of a sanctions
  reader that persists it if clearance retry is being relied upon.
- **2026-10-17** — **`TransactionServiceClient` is now GENERATED from transaction-service's `openapi.yaml` (ADR-0319).** The hand-written interface and DTOs were replaced by a sub-interface of the client built in `openbank-client-transaction`; the welcome-bonus credit keeps its request fields; the response is now the spec's `TransactionResponse` (only `id` and `status` are read elsewhere). **STRIDE-T/S (trust boundary):** the outbound call is the same route, the same NAMED oidc-client `m2m` (Keycloak client `openbank-account`) and the same `SyntheticTaintClientFilter` registration, pinned by the existing `M2mOidcClientIdentityWiringTest`-style wiring assertions and by the consumer pact (literal `/api/v1/transactions`, replayed by transaction-service's `@PactFolder` class). What changes is where the request/response types come from: the provider's own spec, so a spec change now fails this service's compile instead of production, and the request carries the spec's full optional field set serialised as `null` (transaction-service ignores them). No new credential, no new scope, no new network path. Rollback: revert the commit (the hand-written client returns).
- **2026-10-15** — **product-catalog gets an OPA sidecar (issue #12823).** product-catalog (same `accounts` namespace) had no `PolicyDecisionPoint` bean, so its `@Authorize` points logged "no PolicyDecisionPoint bean" per request and enforcement could never be switched on. Its pod now runs an `opa` sidecar on `localhost:8181` with the generated `product-catalog-opa-bundle` (base `rest.rego` + `product_catalog_rest_ext.rego`), and the libs-runtime PDP producer is enabled. **Elevation:** none — `AUTHZ_ENFORCE` stays `false`, so a deny is logged and the request proceeds, and `@RolesAllowed` remains the enforcing gate exactly as before. The new reasons grant human `ROLE_VIEWER` reads, the named synthetic catalog-read journey with `CATALOG_SCOPE_READ`, and authoring/publishing for human staff only; `ROLE_API` alone grants no catalog read, and API callers require an existing named, scoped grant (such as the pension service with `CATALOG_SCOPE_READ`), with every `service-account-*` and `agent:` principal excluded from catalog authoring/publishing (so the edge client's `ROLE_OPERATOR` reaches no catalog write). The synthetic client gains the `profile` scope so its `principal.id` resolves on a cold-started realm. **Spoofing / tampering:** no new ingress — the app container reaches OPA over loopback; OPA decision and management APIs bind only `127.0.0.1:8181`; kubelet probes use the separate read-only diagnostic listener on `0.0.0.0:8282`, so other pods cannot reach the decision API. No NetworkPolicy edge was added. account-service's own call to product-catalog is unchanged and remains fail-open (ADR-0158). Rollback: remove the sidecar and the producer opt-in; the service returns to the no-PDP advisory branch.
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `account_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-30** — Screening gate turned into an ALLOW-list (#8345 follow-up). The gate blocked
  only `HIT` and `REVIEW`; sanctions-service has never returned `REVIEW` (its vocabulary is
  `CLEAR | HIT | POTENTIAL_HIT | WHITELISTED | ESCALATED`), so a `POTENTIAL_HIT` (a 0.65+ fuzzy
  match), an `ESCALATED` case and a response with no `status` all opened the account, and the
  adapter mapped a missing status to `CLEAR`. **Risk class = integrity of the ADR-0032 §C gate**:
  a deny-list against a vocabulary the other side owns fails open on every value it does not
  name. Now `SanctionsScreenResult.permitsOpening` permits only `CLEAR` and `WHITELISTED`; a
  missing status is `UNKNOWN` and blocks. Mitigated by `AccountServiceTest` (parameterised over
  the blocked statuses, red against the old gate), `SanctionsScreeningAdapterTest` and the new
  consumer pact `AccountSanctionsScreenPactConsumerTest`, which pins `CLEAR` and `HIT` as exact
  values and is replayed by sanctions-service. No endpoint, edge or privilege changed.
- **2026-09-30** — **Approval maker provenance (issue #11588).** The account approval response now exposes `makerActorKind` alongside `makerId`; the shared approval store keeps the original seven-field Redis value for old readers and stores provenance in a TTL-matched sidecar. A missing or unrecognized sidecar yields `UNKNOWN`, not a guessed human maker. The delegated savings-proposal path labels its verified party identifier `CUSTOMER_PARTY`, not `HUMAN`. The shared authorizer accepts `AI_AGENT` only when the authenticated JWT `sub` matches the `agent:` principal name; a display-name prefix without that claim no longer grants an agent policy type. An agent-looking name without a JWT becomes `UNKNOWN`, and a human JWT with a different subject remains `HUMAN`. This tightens the policy input but grants no new approver privilege, approval transition or money movement. The residual risk is that upstream identity systems may not attest an AI charter through the service-account token, so such requests must remain labeled as service accounts until a trusted claim is available. Rollback: old pods ignore the sidecar and continue reading the unchanged base record; sidecars expire with approvals.
- **2026-09-28** — **pricing namespace admitted to product-catalog `:8104` (JiRaska/openbank-pricing#1).** The
  `pricing` namespace was adopted under GitOps and its NetworkPolicies are now generated from declared edges,
  which adds `pricing` to the product-catalog ingress allow-list in `accounts`. **Not a new flow:**
  pricing-console already called `http://product-catalog.accounts.svc:8104` live (it was hand-applied and
  unscanned); the edge is now declared and reviewed. **Spoofing / elevation:** unchanged — product-catalog
  still authenticates every caller with a Keycloak JWT and authorises through its OPA sidecar, so network
  reachability grants no data. **Residual:** the edge is plaintext HTTP inside the cluster (baselined in
  `.github/asvs-l3-baseline.txt`); TLS for pricing's edges is a follow-up.
- **2026-09-26** — **Idempotency-Key bound to a request fingerprint on `POST /api/v1/accounts` (#10945).** **Tampering / repudiation:** previously the same `Idempotency-Key` with a DIFFERENT body replayed the first request's response, so a second, different account opening was answered as the first and silently never happened. Now the resource fingerprints method + path + the canonicalised DTO (`RequestFingerprints`, libs #10922) and claims the key ATOMICALLY (`IdempotencyStore.reserve`) before the use case runs: a different request under the key answers **409 `IDEMPOTENCY_KEY_REUSED`**, the same request still in flight **409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`**, and a failed open releases the claim so a retry can run. Because the Redis record expires (24 h) while the `account_idempotency` row (V14) does not, migration V30 adds nullable `account_idempotency.request_hash`, written in the same transaction as the account; `AccountService` refuses a key whose stored hash differs (409) — on the sequential replay path and on the concurrent-loser recovery path — so the check survives Redis expiry or eviction. **Residual window:** Redis records and `account_idempotency` rows written before this deploy have no fingerprint and keep replaying by key alone (Redis for one TTL; legacy rows indefinitely); onboarding-driven opens carry no fingerprint either. No new endpoint, caller, privilege or event. Rollback: revert the code, then `ALTER TABLE account_idempotency DROP COLUMN request_hash` (see V30 header).
- **2026-09-26** — **AuthzProducer replaced by the shared libs-runtime OPA PDP producer** (PR
  #10952). The service-local a per-service AuthzProducer (since consolidated into libs-runtime `OpaPolicyDecisionPointProducer`) is deleted;
  `application.yaml` now sets `openbank.authz.opa-pdp-producer.enabled: true` to opt into
  `OpaPolicyDecisionPointProducer` (openbank-libs-runtime), gated by that build
  property (`enableIfMissing = false`), so the wiring stays off for any service that does not set
  it. The producer is NOT `@DefaultBean`: if this service's own `src/main` ever produces a second
  `PolicyDecisionPoint` bean, `quarkusBuild` fails loudly on an ambiguous CDI dependency instead of
  one silently displacing the other. Same `opa.url`/`opa.path`/`opa.timeout-ms` defaults as the deleted producer
  (`http://localhost:8181`, `/v1/data/openbank/rest/allow`, 500 ms) and the same fail-closed
  behaviour on OPA sidecar failure — `OpaSidecarPolicyDecisionPoint` itself is unchanged, only its
  construction site moved from a per-service copy to the shared producer. No new caller, endpoint,
  network edge or privilege; no new trust boundary.

- **2026-09-25** — **Transport control tightened: OIDC TLS verification is `required` outside `%dev` (#10865).** `quarkus.oidc(-client).tls.verification: none` sat at the top level of `application.yaml`, so it applied to `%prod` too; inert while the in-cluster Keycloak leg is plain http, it would have skipped certificate and hostname validation of the token issuer / JWKS the moment that leg moved to https (Spoofing of the IdP). It now lives under `"%dev":` only, and gate `oidc-tls-verification-profile-scoped` keeps it there.
- **2026-09-06** — **New INBOUND reader on the fleet sweep**, no new route and no new privilege.
  `openbank-analytics-sink` now calls the existing `GET /api/v1/accounts/active` (ADR-0143's
  staff/service sweep, already used by billing-service's cycle scheduler) with an OIDC
  client_credentials token, to seed the account-to-party key for accounts that pre-date the event
  stream (#8792/#2891 — 88 accounts hold a `party_id`, the warehouse had it for 19).
  `accounts/network-policies.yaml` gains the `analytics` namespace as an ingress source, which is
  the change this entry exists for.

  **What widens.** The set of namespaces that may reach this service's REST port grows by one, and
  that namespace now holds a credential (`analytics-sink-oidc`) minted from the SHARED
  `openbank-services` realm client — the same client several services already carry, so this adds a
  holder rather than a new grant. Compromise of the analytics namespace therefore reaches the same
  endpoints that client could already reach from elsewhere; it does not reach anything new. The
  secret ref is `optional: false` on purpose: a credential allowed to be missing sends
  UNAUTHENTICATED requests instead of failing, and the resulting 401 is indistinguishable from
  having no client configured at all (#2929).

  **What does not widen.** The sweep is READ-only and returns the same `AccountResponse` the
  endpoint already served — no new field, and no route added. The projection analytics builds from
  it is written straight to the warehouse sink and is **never republished to Kafka**, so
  `AccountCreated` — a discriminator balance-service, document-service, statement-service and
  campaign-service read verbatim — does not reach them; a backfill that republished would re-create
  balances and re-issue documents for 66 accounts.

  **Residual.** The transport is plaintext in-cluster (`http://account-service.accounts.svc:8100`),
  baselined under ASVS V9.1 exactly as the identical edge from payments, customer-edge and party
  already is; retiring the class is the mesh-mTLS work, not this change. The bearer does not depend
  on the transport.
- **2026-09-07** — Natural-key idempotency on the creation POSTs (ADR-0295, burn-down #8351).
  `grantAuthorization` and `propose` gained check-first replay on their natural keys (grant: the
  full caller tuple restricted to ACTIVE rows; proposal: account/delegate/amount/currency/note
  while PENDING and unexpired). Pockets were already enforced (`uq_account_pockets_acc_ccy`, V7).
  The grant fix touches the delegated-access surface: a retried grant can no longer stack a
  second authority row, and a retried proposal can no longer stack a second executable
  withdrawal instruction awaiting owner approval. No new endpoint, caller, privilege or control
  bypass; the authorization guard still runs BEFORE any replay answer on the proposal path.
- **2026-09-05** — **Inbound REST error surface on the authentication boundary**, no new route,
  caller, edge or privilege. A security abort (anonymous or under-roled caller hitting a
  `@RolesAllowed` route) was rendered by Quarkus REST's built-in handling as the raw exception
  message in a plain-text body under the resource's negotiated `application/json` content-type —
  a 401 whose body was the literal text `Not Authenticated` while declaring itself JSON, which any
  JSON-parsing client (and the VoP consumer pact's anonymous-IBAN-lookup replay, #8803) breaks on.
  Three service-local mappers (`io.quarkus.security` Unauthorized / AuthenticationFailed → 401
  `UNAUTHORIZED`, Forbidden → 403 `FORBIDDEN`) now answer with the standard `ApiError` envelope and
  fixed messages. **Security-relevant half:** the fixed message names neither the failure detail
  nor the underlying mechanism, so the abort leaks strictly less than the raw exception text did;
  status codes are unchanged, so no client-visible signaling about account or authorization
  existence moves. The mappers live in the service rather than libs-runtime because a
  shared-library `@Provider` naming an `io.quarkus.security` type is the #6240 ArC boot-failure
  class (enforced by the `provider-type-classpath` gate). The anonymous 401 itself is now covered
  by contract: the VoP pact interaction is replayed with the `@TestSecurity` identity cleared
  (TestIdentityAssociation), so "no caller identity → 401" is verified, not assumed. RBAC, OPA and
  authentication itself are untouched. **Risk class:** availability/observability plus disclosure
  hardening; no money mutation and no new principal. Rollback: delete the three mappers and the
  aborts fall back to Quarkus' built-in text rendering. (#8803)

- **2026-09-04** — **Inbound REST error surface on account opening**, no new route, caller, edge
  or privilege. Two sanctions-screening outcomes rendered 500 INTERNAL_ERROR through the generic
  mapper: an unreachable screening service (the gate fails closed, ADR-0032 §C) and a policy
  refusal (HIT/REVIEW). They now answer 503 with `Retry-After: 30` and 422 respectively, via two
  dedicated mappers in `ExceptionMappers.kt`; the routine policy refusal also stops logging at
  ERROR with a full stack (WARN, no stack), so it no longer consumes this money-path service's
  5xx error budget. **Security-relevant half — the disclosure the naive fix would have shipped:**
  re-parenting `AccountOpeningBlockedByScreeningException` to `IllegalStateException` would have
  fixed the status and put the matched sanctions name plus partyId into the response body
  (libs-runtime's 422 mapper echoes `exception.message`), handing the caller a sanctions-list
  oracle. The mapper bodies are fixed strings naming neither; a unit test asserts the matched
  name and partyId appear nowhere in the body, and that a refusal with a match is
  indistinguishable from one without. RBAC, OPA and the screening call itself are untouched.
  **Risk class:** availability/observability plus disclosure hardening; no money mutation and no
  new principal. Rollback: delete the two mappers and both types fall back to the generic 500
  mapper. (#8512)

- **2026-09-03** — **Inbound REST error surface on the authorization routes**, no new route, caller,
  edge or privilege. Revoking an authorization that does not exist answered 500 INTERNAL_ERROR; it now
  answers 404, via two service-local mappers (`AuthorizationNotFoundExceptionMapper`,
  `AuthorizationNotOnAccountExceptionMapper`) added to the existing
  `com.openbank.account.infrastructure.rest.ExceptionMappers` file. RBAC, OPA action
  (`account.authorize`) and the revoke logic are untouched — only the status and body of an
  already-refused request change. **Security-relevant half:** the cross-account case
  (`AuthorizationNotOnAccountException`) previously leaked through the generic 500 and now returns a
  body byte-identical to the unknown-id case, closing an authorization-id existence oracle for an
  operator scoped to a different account; a unit test asserts the two bodies match field for field.
  **Risk class:** availability/observability (a client fault stops consuming this money-path service's
  5xx error budget) plus the enumeration hardening above; no money mutation and no new principal.
  Rollback: delete the two mappers and both types fall back to the generic 500 mapper. (#5913)

- **2026-08-27** — **New tightly scoped inbound diagnostic edge:** the sandbox's
  `journey-product-catalog-read` k6 CronJob may make one read-only request to
  product-catalog `:8104`. The additive NetworkPolicy selects both its `observability`
  namespace and its immutable journey pod labels; it does not admit Grafana, Prometheus,
  or any other observability workload. The Job has no ServiceAccount token or credentials
  and the endpoint returns only the public product list. This is a production-like
  availability assertion, not an access-control bypass: Product Catalog still owns
  request handling, and removing the policy restores fail-closed connection denial.

- **2026-09-24** — **New synthetic principal on that edge (#7324):** the same journey now
  authenticates as the Keycloak client `openbank-synthetic-catalog-read`. It holds no realm
  role (explicitly not `ROLE_API`, `fullScopeAllowed: false`); its only grant is the
  `catalog:read` client scope, which `CatalogScopeRoleMapper` maps to `CATALOG_SCOPE_READ`, so it
  reaches only product-catalog's read endpoints that admit that role (never author or publish) and no other
  service. The secret is Keycloak-generated, stored at Vault KV `keycloak/synthetic-catalog-read`
  and projected by an ExternalSecret only into the labelled journey pod; the script never logs
  the secret, token or bodies. The added Keycloak ingress rule admits only that pod on `:8080`.
  Rollback: disable the client in Keycloak; the journey then fails red on the token request.

- **2026-08-26** — The operator approval inbox gains a bounded, read-only
  `GET /api/v1/accounts/approvals` edge. It exposes only the pending approval id, action,
  resource id, maker id and creation time to callers already holding `ROLE_OPERATOR` or
  `ROLE_ADMIN`, with the same OPA policy boundary as the checker decision endpoint. The result is
  capped at 200 and ordered oldest first; it cannot approve, reject or execute an action. The
  existing random ids, 24-hour Redis TTL, maker/checker separation and one-time execution checks
  remain unchanged. **Risk class:** confidentiality (operator workflow metadata) and bounded Redis
  read load; no new principal, service-to-service edge or money mutation. Rollback: remove the GET
  route and let the admin UI report the account source unavailable; the decision path is unaffected.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or control bypass: sanctions, SCA and all other downstream controls still see the journey. It prevents synthetic activity from becoming indistinguishable before a downstream persistence/event boundary; a separate fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-20** — Product-catalog product/currency enforcement (#668). This existing reference-data
  edge now authenticates with the `openbank-services` OIDC client and validates a confirmed product's
  currency before account creation. It deliberately preserves ADR-0158's fail-open posture only for
  network/5xx unavailability: a definite 404 or incompatible currency cannot create an account.
  Product-catalog cannot mutate accounts, and account-service never accepts a catalog currency from the
  caller. Tests cover compatible, missing and mismatched currency responses. Rollback: revert the
  validation while retaining the OIDC client filter required by catalog reads.

- **2026-08-17** — **New inbound trust edge: the `lending` namespace.** #3931 added `lending` as
  an allowed ingress peer in this component's `network-policies.yaml`, so `lending-service` can
  now reach this service's `GET /api/v1/accounts/iban/{iban}` from inside the cluster —
  resolving the borrower's own CURRENT account for a loan disbursement (`account.read`, the same
  M2M `openbank-services` client already trusted by ~10 other callers, §2). Read-only; no
  mutation reachable from this edge. Risk class = **information disclosure** at most (an
  IBAN→account/party lookup), bounded the same way as every other `openbank-services` caller —
  the NetworkPolicy decides reach, `@RolesAllowed`/OPA still decide permission. Rollback: drop
  the `namespaceSelector` entry for `lending`. See `docs/threat-models/openbank-lending-service.md`
  §2 items 7-8 for the calling side.
- **2026-08-16** — Account close (TOP-10 #10, part 2): `POST /{accountId}/close` gains a balance
  guard (`AccountNotEmptyException`, mapped to 422) and threads `customerPartyId` +
  `ownershipRefusal` through the endpoint the same way the goal/nickname endpoints already do, so
  `requestedBy` on `AccountClosedEvent` reflects the real caller instead of always being stamped
  as the operator. **No new trust boundary and no new edge route** — this endpoint stays
  operator/admin-only (`@RolesAllowed(OPERATOR, ADMIN)`); customer-edge deliberately does NOT
  gain a close proxy in this change (see the 2026-08-05 entry below — `account.close` is
  explicitly `prohibited` for the edge's M2M principal after #3734, and reopening that needs its
  own explicit decision, not a side effect of this PR).
  - **S (Spoofing):** unchanged — same OIDC bearer + role gate as before; the new
    `customerPartyId` header path only narrows who a call can act as (via `ownershipRefusal`), it
    does not widen who can call the endpoint.
  - **T (Tampering):** the new guard is itself the tampering-relevant change — it prevents a
    close from silently discarding a nonzero balance. **Known limitation, not a full fix:**
    the balance read and the close persist are not atomic (no lock spans balance-service and this
    service's own row), so a credit settling in that window still lands on the now-CLOSED
    account; and the guard only sees *currently booked/reserved* balance, not money already in
    flight (a future-dated standing order or a transfer on its documented value-date delay reads
    as zero today and still executes later against a closed account). Closing either gap needs
    cross-service coordination (balance-service locking, or a standing-order-service/sepa-instant
    check) that does not exist yet — flagged as a residual risk in §5, not silently absorbed into
    this entry's risk class.
  - **R (Repudiation):** `AccountClosedEvent.reason` and (now) the real `requestedBy` give a
    better audit trail than before, not a worse one — this is a strict improvement on the
    pre-existing gap where every close was attributed to a generic operator id.
  - **I (Information disclosure):** the 422 error message echoes the account's currency + booked
    amount back to the caller (`"still holds money in CZK 1250.00"`). Only reachable by an
    OPERATOR/ADMIN-role caller today (endpoint is not edge-exposed), so no new exposure to an
    unauthenticated or customer-scoped principal.
  - **D (Denial of service):** one additional synchronous `balancePort.getByAccount` call per
    close attempt — bounded, same trust boundary as the existing balance reads this service
    already makes.
  - **E (Elevation of privilege):** none — `@RolesAllowed`/`@Authorize(action = "account.close")`
    unchanged; `account.close` remains in the `prohibited` set for the edge M2M principal.
  **Risk class = low-to-medium** (prevents a real money-stranding gap, but the fix is best-effort
  — see §5 residual risk). Money-path service (`rules.yaml: money_path_services`) — this entry
  satisfies the threat-model requirement for the 2-approval gate (CLAUDE.md rule 7 / rule #8
  above); PR review confirmed the two limitations above before this entry was written, they are
  not something a later audit had to discover.

- **2026-08-16** — Account rename (TOP-10 #10, part 1): `PATCH /api/v1/accounts/{accountId}/nickname`
  (`nickname` — nullable, VARCHAR(60)). No new trust boundary, no new service, no money movement —
  same shape as the 2026-07-03 savings-goal entry below, which this mirrors field for field.
  - **S (Spoofing):** identical path — the edge authenticates the customer JWT and forwards
    `X-Customer-Party-Id`; account-service's `ownershipRefusal` re-checks ownership as
    defense-in-depth before accepting operator/service-role requests.
  - **T (Tampering):** nickname is customer-authored free text — bounded to 60 chars (VARCHAR(60)
    + app-side `require`), forwarded through the edge via Jackson re-serialization (not string
    interpolation) so it cannot break out of the JSON body.
  - **R (Repudiation):** no new event/audit trail — cosmetic customer preference, not a money-path
    state transition; the `accounts.updated_at` / optimistic `version` bump is the only trace, same
    as the goal fields.
  - **I (Information disclosure):** returned only on the owning customer's own `GET /accounts/{id}`
    (or operator/admin reads) — no new read endpoint. PII-adjacent (customer-authored text) —
    nulled on GDPR Art. 17 erasure alongside `legalName`/goal fields (`anonymizeByPartyId`
    extended, not a new erasure path).
  - **D (Denial of service):** plain synchronous DB write through the existing `update()` path — no
    new external call, no new failure mode beyond "account not found" (404).
  - **E (Elevation of privilege):** none — reuses `account.update` (service-side) and
    `customer.accounts.nickname.write` (edge-side, under the existing `customer.*` self-service OPA
    rule — no new policy rule needed).
  **Risk class = low** (customer-preference metadata, no money movement, no new trust boundary).
  Flyway `V20__account_nickname.sql`: `nickname VARCHAR(60)`, nullable. Rollback: `ALTER TABLE
  accounts DROP COLUMN nickname` + revert commit.
  Money-path service (account-service is in `rules.yaml: money_path_services`) — this entry
  satisfies the threat-model requirement for the 2-approval gate (rule #8); the change itself moves
  no money and needs no additional compensating control beyond what's documented above.

- **2026-08-09** — **`BalanceServiceClient` now reads and forwards a spendable figure the raw projection did not carry (#1745).** `effectiveAvailableAmount` on the wire is nullable and defaults to `availableAmount` when absent, so this service tolerates talking to an older balance-service during a rollout. **Risk class = none new**: this is a client-side interpretation change on an existing inbound field from an already-trusted M2M dependency (balance-service is inside this service's own trust boundary, not a new edge), no new endpoint, no new listener, no authorization change. The only new datum this service now trusts is a number it already trusted the shape of. Rollback: revert the mapping; the field is additive on balance-service's side and nothing here persists it.


- **2026-08-09** — New inbound caller: `fraud-service` (ADR-0220 D3.5, issue #2749). Its new
  `AccountServiceClient` (fraud-service's first-ever outbound rest-client) calls
  `GET /api/v1/accounts/{accountId}` — an existing read-only, already-`@PermitAll` lookup, so no
  endpoint or authz rule changed — to resolve the `partyId` a repeated-REVIEW fraud-hold applies
  to. **New trust boundary**: fraud-service's namespace now has NetworkPolicy ingress to
  account-service (`openbank-infra/gitops/components/accounts/network-policies.yaml`), and OIDC
  M2M via the shared `openbank-services` client (already trusted by ~10 other callers on this
  same read). Plaintext in-cluster (V9.1 baseline, same as every other caller here) — no TLS
  listener exists to point at instead. account-service's own state, endpoints and mutation authz
  are unchanged; this adds a reader, not a writer.

- **2026-08-05** — Trust-boundary change (#3734): `operator-account-write` now excludes `service-account-*` principals, and a new `prohibited` veto closes `account.{close, freeze, unfreeze, authorize, approval.decide}` to `service-account-openbank-edge`. The role_action_matrix grants ALL ten account.* actions to ROLE_OPERATOR (which the edge service-account carries) and matrix-allows bypasses rule-level exclusions, so both paths needed closing. The edge's verified customer self-service — `account.{create, update}` via `service-edge-account-m2m` (onboarding open-account, pocket add/close, savings goal, ADR-0104/ADR-0153) — is preserved; the shared client keeps `account.read`. Ext moved from generator heredoc to standalone `account_rest_ext.rego` with a 13-test opa suite.

- **2026-08-07** — No trust boundary moved: the `sanctions-service` and `product-catalog`
  rest-client **defaults** in `application.yaml` were changed from `http://openbank-sanctions-service:8123`
  and `http://openbank-product-catalog:8080` to `http://localhost:8123` / `http://localhost:8104`
  (issue #3931). Neither `openbank-` name is a Service in any namespace, and the product-catalog
  port was wrong as well (the Service is `product-catalog:8104` in `accounts`). **These defaults
  were dead in every deployed environment** — the account-service Deployment sets
  `SANCTIONS_SERVICE_URL` and `PRODUCT_CATALOG_SERVICE_URL` (the latter at the KEDA HTTP
  interceptor, with `PRODUCT_CATALOG_API_HOST_OVERRIDE`) — so no deployed request path changes,
  and both edges keep their existing postures (sanctions fails **closed**, product-catalog fails
  **open**, §6 2026-07-09 and 2026-06-06 entries). The change matters for local dev, where the
  screening gate previously failed closed against a name that could never resolve, and it clears
  the last findings blocking `incluster-hostname-resolution` from `mode: advisory` to `enforced`.
  Sibling services on the same edges (`fx`, `kyc`, `sepa-payment`, `billing`, `document-service`)
  already used these localhost defaults; account-service was the outlier.
- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. Six parameters: `Idempotency-Key` on openAccount, `currency` on resolvePocket, and the `partyId`/`role` and `partyId`/`intent` pairs on the two authorization-check endpoints. The authorization pairs are the security-relevant ones: they are the INPUTS to an access decision, so a null reaching the use case is a decision taken on an absent subject rather than a rejected request. No new caller, no new boundary; the endpoints and their `@RolesAllowed`/`@Authorize` gates are unchanged, and every guard runs AFTER authorization. Rollback: revert the commit (restores the 500).
- **2026-08-03** — Propose-only savings withdrawal: the owner's approval now SPENDS an SCA
  challenge (ADR-0232 AC8). **New outbound trust boundary** `account-service → sca-service`
  (`POST /api/v1/sca/challenges/{id}/consume`) — this service can now consume a customer's
  single-use authentication factor, which it previously could not do at all.

  Three defects made the flow impossible and each is a threat in its own right:

  - **Replay (fixed).** The challenge was READ and never consumed, so one approved ceremony
    authorised unlimited proposals. RTS Art. 5 single-use was not met. `consume` is atomic on
    `consumedAt`, so two concurrent approvals cannot both win.
  - **Availability (fixed).** `verifyDecisionSca` no longer pre-checks `status == "COMPLETED"`
    before consuming — the same defect as #3537 in delegation-service, in a second service.
    Nothing a customer can reach promotes a decoupled challenge (customer-edge exposes
    create/read/decision only;
    `decision` records the signed device decision without promoting), so every owner approval
    failed. Party and purpose are checked here; promotion and approval enforcement belong to
    `consume`, which owns them.
  - **`SAVINGS_WITHDRAW_APPROVAL` was absent from `ScaPurpose`**, a closed enum, so the challenge
    could not be created. Found only by trying to falsify the fix; the suite was green either way.

  Expiry: a 7-day window with a `suspend fun` sweep (`rules.yaml: scheduled_methods` — a plain
  `@Scheduled` method has no Vert.x context and would never run). The decision path reads the
  window rather than the stored status, and expiry is checked BEFORE the SCA leg so a doomed
  decision does not burn the owner's one-shot factor.

  **Residual, stated plainly: no money moves.** Nothing consumes `SavingsWithdrawalApproved`, and
  customer-edge exposes no route for these paths, so approval produces an event and a row. AC8 is
  not done. `consume` is exercised only against a stub — no consumer pact, no provider replay — so
  the outbound edge introduced here is the least verified part of the change.

- **2026-07-09** — Account opening validates against product-catalog (ADR-0158, issue #668).
  New outbound trust boundary: `account-service → product-catalog` (`GET /api/v1/products/{id}`,
  unauthenticated, sync). `openAccount` now rejects a `productId` product-catalog confirms does
  not exist, or that exists but is not `ACTIVE`. **Deliberately fail-open** on product-catalog
  unavailability (timeout/5xx) — a different posture from the adjacent sanctions gate, which
  fails closed: product-catalog is reference data (`rules.yaml: money_path_services` does not
  list it), not a regulatory control, so an outage there must never block account opening.
  New `ProductNotEligibleException` maps to 422 via the existing libs-runtime
  `IllegalStateExceptionMapper`. No DB schema change; rollback = revert the commit.
- **2026-06-09** — Customer-mediated ownership guard on the read endpoints (`getAccount`,
  `getAccountByIban`, `getBalance`): when `X-Customer-Party-Id` is present the account must belong to
  that party (else 404). Defense-in-depth for the edge IDOR fix (security finding A1). No data-flow or
  trust-boundary change; operator/service reads unaffected. Tested by `AccountSecurityContractTest`
  (decision) + `AccountApiIT` (end-to-end header behaviour).
- **2026-05-30** — Added `account_outbox_seq` (Hibernate sequence fix). Additive DDL only:
  no new data flow, external surface or trust boundary. Risk class = **availability** (a missing/
  wrong sequence breaks INSERTs); mitigated by the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`). Rollback: `DROP SEQUENCE`.
- **2026-06-01** — IBAN generation correctness (`IbanGenerator` + new `CzechAccountNumber` in
  openbank-libs). The previous generator emitted a padded `System.nanoTime()` tail under a hard-coded
  `0000` bank code: ISO 13616 mod-97-valid but with a **BBAN that no Czech bank could issue** (no ČNB
  169/2011 Sb. mod-11 on prefix/base) — i.e. a syntactically-valid IBAN naming a nationally
  **non-existent** account. New code composes `bankCode(4) + prefix(6) + base(10)` where the base
  satisfies the national mod-11 weighting, *then* adds the mod-97 check digits — both checks now hold.
  **Risk class = integrity / correctness** (a money-path actor relies on the IBAN resolving to a real
  national account number; a bad BBAN would fail downstream STEP2/CERTIS validation or mis-route a
  credit). No new data flow, endpoint, or trust boundary — the BBAN is generated server-side, never
  caller-supplied, so no new injection surface. Bank code is config (`openbank.account.bank-code`,
  placeholder `2010` in sandbox; production MUST set the real ČNB-assigned code). Mitigated by
  `CzechAccountNumberTest` (known-good/known-bad mod-11 vectors incl. the published `19-2000145399/0800`
  → `CZ65…` vector, and a 2 000-iteration generate-and-revalidate loop) and `IbanGeneratorTest`
  (every generated IBAN re-validated under **both** mod-97 and decomposed mod-11). No DB change;
  rollback = revert the commit (new IBANs only; previously-issued values are unaffected).
- **2026-06-01** — Added `GET /api/v1/accounts/search?q=` (trigram IBAN-fragment search; pg_trgm GIN
  index via migration `V10`). Touches the **I — information disclosure** row: substring search is an
  account-enumeration surface. New endpoint, **no new trust boundary** (same OIDC + RBAC as the existing
  reads). The surface is bounded in the application layer: endpoint is `@RolesAllowed(SERVICE, VIEWER,
  OPERATOR, ADMIN)` — never `@PermitAll`, locked by `AccountSecurityContractTest`; a minimum fragment
  length (≥2 chars after normalization) refuses near-full scans; page size is capped at 50; keyset
  cursor; gateway rate limits apply as for `/iban/{iban}`. User input is escaped for LIKE wildcards
  (custom `ESCAPE '!'`) so a typed `%`/`_` matches literally — no wildcard-injection broadening.
  **Risk class = confidentiality** (over-broad enumeration); the trigram index changes only the access
  path, not who may query. Mitigated by `AccountServiceTest` (normalization, min-length refusal,
  cursor/cap behaviour) + the contract test. Rollback: `DROP INDEX idx_accounts_account_number_trgm`.
- **2026-06-06** — Added sanctions screening gate at `openAccount` (ADR-0032 §C). New synchronous
  trust boundary: account-service → sanctions-service (OIDC M2M, client credentials, in-cluster).
  **STRIDE analysis:**
  - **S (Spoofing):** M2M call uses Keycloak-issued client credential token; the token is short-lived
    (60 s) and verified by sanctions-service. OidcClientRequestReactiveFilter handles refresh.
  - **T (Tampering):** the screening request is idempotent by `idempotencyKey`; the result cannot
    be replayed to open a second account (the key includes `partyId` + `openAccountIdempotencyKey`).
  - **R (Repudiation):** `sanctions_screened_at` + `sanctions_status` are persisted on the `accounts`
    row. The outbox `AccountCreatedEvent` carries the status so downstream can audit independently.
  - **I (Information disclosure):** the party name sent to the screening service is already an
    asset in party-service; sending it to sanctions-service adds a new recipient but not a new
    exposure to untrusted parties (M2M, in-cluster only).
  - **D (Denial of service):** gate **fails closed** — if sanctions-service is unreachable,
    `AccountScreeningUnavailableException` propagates and the account is NOT opened. The caller
    should retry after the availability event. Connect timeout 3 s, read timeout 5 s.
  - **E (Elevation of privilege):** no privilege change; the screening call is synchronous and
    blocking — the handler cannot be bypassed by an async race. A HIT result throws immediately
    before any DB write.
  **Risk class = AML/CFT compliance** (a missed HIT would allow a sanctioned entity to open an account).
  **Residual risk:** if sanctions-service itself returns a wrong CLEAR for a HIT, account-service
  cannot detect it. Mitigated by: sanctions-service has its own threat model; list refresh cadence
  is a compliance decision (outside scope here); manual periodic reconciliation via the admin-UI
  onboarding cockpit (ADR-0068).
  Flyway `V11__account_sanctions_screening.sql`: `sanctions_screened_at TIMESTAMPTZ`, `sanctions_status VARCHAR(20)`.
  Rollback: `ALTER TABLE accounts DROP COLUMN sanctions_screened_at, DROP COLUMN sanctions_status` + revert commit.
- **2026-06-08** — Welcome-bonus auto-grant (`PartyEventConsumer` → `WelcomeBonusPort`/
  `TransactionServiceClient`). On account activation, account-service makes its **first outbound
  service call**: an M2M `client_credentials` request (oidc-client `openbank-services`, ROLE_OPERATOR)
  to transaction-service `POST /api/v1/transactions` initiating a 100k CZK incoming credit. **New trust
  boundary** (service↔transaction-service, see §2 DFD) and a new STRIDE row (Spoofing/EoP via the M2M
  secret, see §4). **Risk class = integrity / elevation-of-privilege** (the secret can mint operator
  tokens on the money path). Mitigations: secret only in K8s Secret/Vault (never image/git), rotatable;
  the grant is **flag-gated `openbank.welcome-bonus.enabled` default-OFF and sandbox-only** (it conjures
  money from the bank clearing account — must never run in prod); idempotency-keyed on the account id so
  re-delivery cannot double-pay; grant is best-effort so a failure never blocks activation. Residual
  risk: transaction-service authorizes on role alone, not caller identity (accepted in sandbox; a
  per-caller allowlist / mTLS-SPIFFE identity is the production follow-up). Mitigated by
  `PartyEventConsumerTest` (enabled/disabled/grant-failure isolation). Rollback: flip the flag OFF (or
  revert the commit); no DB or schema change. Money-path PR — see PR #555 / #554.
- **2026-06-29** — Removed non-atomic pocket exchange (`POST /api/v1/accounts/{id}/pockets/{from}/exchange`,
  ADR-0110 §3). The endpoint had no live callers (the canonical path is the edge service using a
  single cross-currency TRANSFER through transaction-service, ADR-0110 §1). Removing it eliminates:
  the account-service → fx-service trust boundary, the dangling-debit failure mode (DEBIT without
  matching CREDIT on partial failure), and the dual-settlement complexity. The trust boundary entry
  above is removed from the DFD. No DB change; no Flyway migration needed.
- **2026-07-03** — Optional savings goal on `Account` (ADR-0153): `PUT`/`DELETE /api/v1/accounts/
  {accountId}/goal` (goal_name, goal_target_minor_units, goal_target_date — all nullable). No new
  trust boundary, no new service, no money movement.
  - **S (Spoofing):** same customer-mediated path as pocket add/close — the edge authenticates the
    customer JWT and forwards `X-Customer-Party-Id`; account-service's `ownershipRefusal` re-checks
    ownership as defense-in-depth (the header is advisory per the edge's own comment) before
    accepting operator/service-role requests.
  - **T (Tampering):** goal name is customer-authored free text — bounded to 120 chars (VARCHAR(120)
    + app-side `require`), forwarded through the edge via Jackson re-serialization (not string
    interpolation) so it cannot break out of the JSON body. `targetMinorUnits` validated positive
    server-side (both edge and account-service) before persisting.
  - **R (Repudiation):** no new event/audit trail — a goal is customer preference metadata, not a
    money-path state transition (ADR-0153 "Neutral" consequence); the `accounts.updated_at` /
    optimistic `version` bump on the row is the only trace, same as any other field-level update
    via the existing generic `AccountRepository.update()`.
  - **I (Information disclosure):** goal name/target are returned only on the owning customer's own
    `GET /accounts/{id}` (or operator/admin reads) — no new read endpoint, no new exposure surface.
    PII-adjacent (customer-authored text) — nulled on GDPR Art. 17 erasure alongside `legalName`
    (`anonymizeByPartyId` extended, not a new erasure path).
  - **D (Denial of service):** plain synchronous DB write through the existing `update()` path — no
    new external call, no new failure mode beyond "account not found" (404) already handled by
    `requireAccount`.
  - **E (Elevation of privilege):** none — reuses `account.update` action already scoped to
    `ROLE_OPERATOR`/`ROLE_ADMIN` (service-side) and `customer.accounts.goal.write` (edge-side, under
    the existing `customer.*` self-service OPA rule — no new policy rule needed).
  **Risk class = low** (customer-preference metadata, no money movement, no new trust boundary).
  Flyway `V13__savings_goal.sql`: `goal_name VARCHAR(120)`, `goal_target_minor_units BIGINT`,
  `goal_target_date DATE` — all nullable. Rollback: `ALTER TABLE accounts DROP COLUMN goal_name,
  DROP COLUMN goal_target_minor_units, DROP COLUMN goal_target_date` + revert commit.
  Money-path service (account-service is in `rules.yaml: money_path_services`) — this entry
  satisfies the threat-model requirement for the 2-approval gate (rule #8); the change itself moves
  no money and needs no additional compensating control beyond what's documented above.
- **2026-07-08** — Wired the four-eyes (maker-checker) enforcement *mechanism* (ADR-0155) onto
  `account.freeze`, mirroring the sepa-payment pilot (issue #413). New ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`)
  (`RedisApprovalStore` producer) and `PATCH /api/v1/accounts/approvals/{id}` checker-decide
  endpoint (`@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)`, `@Authorize(action =
  "account.approval.decide")`); two new exception mappers (`SelfApprovalNotAllowedMapper` → 403,
  `InvalidApprovalStateMapper` → 409). STRIDE supplement added in §4a above. **`authz.four-eyes.
  enforce` stays `false`** — no behavior change to any existing request; this PR only wires the
  mechanism. Rollback: revert the commit (no DB/schema change; `ApprovalStore` records live in
  Redis with a TTL).
- **2026-07-10** — Added `GET /api/v1/accounts/active` (fleet-wide ACTIVE-account sweep,
  cursor-paginated; ADR-0143: the "list every billable account" read billing-service's cycle
  scheduler discovers its batch from, issue #548). Touches the **I — information disclosure**
  row: like `/search`, this is an account-enumeration surface — and a deliberately *broader* one
  (no fragment required). Bounded the same way: `@RolesAllowed(SERVICE, VIEWER, OPERATOR,
  ADMIN)` — never `@PermitAll`, asserted end-to-end by `ActiveAccountsApiIT` (401/403/200);
  page size capped at 200 (`MAX_ACTIVE_LIST_LIMIT`) so one request cannot dump the whole book;
  keyset cursor (stable under concurrent open/close); returns only ACTIVE rows, so a billing
  sweep can never pick up a CLOSED/FROZEN account. No query input beyond limit/cursor — no
  injection surface (status is a server-side constant, cursor decodes to a UUID or 500s before
  any query). **Risk class = confidentiality** (fleet-wide enumeration by an over-privileged or
  compromised staff/service token). Residual: any caller with an allowed role sees the whole
  active book — acceptable because the roles are staff/M2M only and the same information is
  already reachable via repeated `/search` paging; gateway rate limits apply. No DB change, no
  new index (status + PK keyset uses the existing primary key). Rollback: revert the commit.
  The published pagination contract (#18989) describes the existing response keys: effective
  `limit`, `hasNextPage` and an opaque `nextCursor` when more rows exist. This correction preserves
  the existing role checks, page-size caps and cursor query.
- **2026-07-17** — Fixed `AccountAuthorizationRepositoryImpl`: every method ran without a reactive
  session/transaction, and `save` mapped the domain to a fresh entity and `persist`ed it. Against a
  real DB the whole authorization feature was non-functional — grant returned 422 (`No current
  Mutiny.Session found`) and revoke/suspend/reinstate would have hit `account_authorizations_pkey`
  on the application-assigned `@Id` (INSERT scheduled for an existing row). Masked because
  `AuthorizationServiceTest` mocks the repository and no IT exercised the flow. Reads now wrap
  `Panache.withSession`; `save` wraps `Panache.withTransaction` + `session.merge` (upsert). This is
  an **integrity/availability** fix — access-grant/revocation on an account is a security control
  (an un-revocable authorization is a real EoP risk); it must actually persist. No API/DB change.
  Verified by `AccountAuthorizationLifecycleIT` (real Postgres: grant→revoke→REVOKED; fails-first on
  the old code with 422). Same `persist`-vs-`merge` class as consent-service #1553; tracked in #1600.
  Rollback: revert the commit.
- **2026-08-01** — Delegation-grant enforcement projection (ADR-0232 D3, issue #2990):
  `account_delegation_projection` fed by `DelegationEventConsumer` from
  `openbank.delegation.events`, and `AuthorizationService.isAuthorized` gains a third disjunct —
  owner OR legacy `AccountAuthorization` OR an ACTIVE in-window delegation grant. **Risk class =
  elevation of privilege / confused deputy.** Key properties: **a grant only counts when the party
  who ISSUED it owns the account** — the projection carries `grantor_party_id` and the guard
  compares it to `account.partyId` on every call. Without that the disjunct made a projection row
  authority in itself: matching on (accountId, granteePartyId) alone meant a grant naming somebody
  else's account was enforced against that account, so two colluding parties could mint payment
  rights over a stranger's money using nothing but their own valid SCA. delegation-service also
  verifies ownership at offer time; this is the half that re-evaluates per request rather than
  trusting a verdict reached once, and it is the last check before the money path. Further:
  enforcement is local-only (no synchronous call to delegation-service on the request path —
  guarded by `NoDelegationRestClientTest`); the guard is additive (delegation can only ADD access,
  never remove the owner's); per-transaction ceilings and currency match are enforced for
  PAYMENT_ONLY; a missed close event would leave access open, so consumer failures dead-letter
  instead of being swallowed (the worst drift direction is a REVOKED grant staying enforceable —
  the DLQ preserves the close for replay); projection rows key on the grant id, so redelivered
  activates are idempotent. Residual: seconds-level revoke propagation documented in ADR-0232;
  card/savings/propose-only scopes land in their owning services' slices. Rollback: revert the
  commits; the projection table is droppable without touching `account_authorizations`.
- **2026-08-01 (savings slice)** — SAVINGS_GOAL grants join the delegation projection
  (issue #2990): the projection gains `resource_type` (V17), the consumer projects
  ACCOUNT and SAVINGS_GOAL events into typed rows, and `SavingsGoalDelegationGuard`
  answers DEPOSIT / WITHDRAW / PROPOSE_WITHDRAW as owner OR an ACTIVE in-window grant
  via `GET /api/v1/accounts/{id}/savings-goal/delegation/check` (reuses `account.read`
  OPA action). **Risk class = elevation of privilege across resource types**: a savings
  grant must never satisfy an account question — enforced by resource-type filtering in
  every guard query and proven by the IT (savings grant → account READ_ONLY stays
  denied). Savings goals are account metadata (ADR-0153), so SAVINGS_GOAL grants key on
  the owning account id by convention — which means a grant naming a stranger's account
  reaches this guard exactly as it reached the account guard, and `SAVINGS_WITHDRAW`
  moves money. The same issuer-must-own-the-account check therefore applies here:
  `grant.grantorPartyId == account.partyId`, evaluated per request.
  PROPOSE_WITHDRAW answers the maker-half of the propose-only flow only; the
  approval-inbox execution half is the AC8 follow-up.
  Rollback: revert; V17 is a droppable column.
- **2026-08-01 (propose-only slice)** — AC8 propose-only withdrawal flow (ADR-0232 D8,
  issue #2990): a delegate holding only SAVINGS_PROPOSE_WITHDRAW creates a
  `WithdrawalProposal` (V18) paired with an ADR-0155 `PendingApproval`; the owner's
  SCA-bound decision (purpose `SAVINGS_WITHDRAW_APPROVAL`, party-bound to the owner)
  is the ONLY path to APPROVED, which emits `SavingsWithdrawalApproved` as the
  executable instruction for the payments path. **Risk class = social-engineering /
  maker-checker bypass.** Structural properties: the delegate can never decide (owner
  check at the service + store-enforced segregation of duties), never executes (no
  execution endpoint exists for delegates at all — approval IS the execution
  trigger), approval and instruction share one outbox transaction (no
  approved-but-uninstructed state), SCA is purpose- and party-bound (a stolen or
  cross-purpose challenge fails). Residual: the Redis PendingApproval TTL (24h) is
  the proposal's effective expiry — a decided-late approval still fails at the store
  (PENDING-only decide). Rollback: revert; V18 is a droppable table.

- **2026-08-02** — **New inbound trust edge: the `delegation` namespace.** `#3414` added
  `delegation` as an allowed ingress peer in this component's `network-policies.yaml`, so
  `delegation-service` can now reach this service's API from inside the cluster. A NetworkPolicy is
  coarse — it decides *reach*, not *permission* — so the actual authorization is unchanged and still
  rests on OIDC (`@RolesAllowed`) plus the OPA sidecar (ADR-0034); this edge widens who may attempt a
  call, not who may succeed. Risk class = **elevation of privilege** if a policy gap exists on an
  endpoint that previously had no in-cluster caller: network reach was an implicit second control for
  such endpoints and is now gone for this peer. Per ADR-0232 delegation-service holds
  `DelegationGrant` and enforcement stays with the product services, which build their own local
  projection — so a compromised or buggy delegation-service should not be able to grant access it
  never had, and that property is the mitigation this edge depends on. Rollback: drop the
  `namespaceSelector` entry for `delegation`. Recorded here because #3431's measurement showed this
  change landed with no threat-model update.

- **2026-08-03** — **The delegation projection reaches the money path** (ADR-0232 D3/D5, issue
  #2990 AC9). `AuthorizationService.authorizeDelegatedPayment` and
  `GET /api/v1/accounts/{accountId}/delegation/payment-authorization` (Authorize action
  `account.read`, edge-proxy role set — same gate as the savings-goal `/check`) answer whether a
  NON-OWNER may debit an account, and customer-edge's domestic-payment route now calls it. Until
  now `isAuthorizedForAmount` had **zero callers**: the grant, the events and the projection were
  live while a delegate could not actually pay, so this is the change that turns a stored grant
  into money movement. Risk class = **elevation of privilege**. Structural properties relied on:
  (a) the decision stays HERE, because this is the only service holding both the projection and the
  account's true owner — a caller-side copy would be a second rule free to drift, with the
  money-path copy the stale one; (b) the `issuedBy(ownerPartyId)` gate is re-evaluated on every
  request, so a revoked or non-owner-issued grant cannot authorise a debit even if it once did;
  (c) the response carries `delegationId`/`grantorPartyId` **only** on an authorising DELEGATED
  outcome, so a refusal does not disclose that a grant exists; (d) refusals are classified
  (NO_GRANT / LIMIT_EXCEEDED / ACCOUNT_NOT_FOUND) for the audit trail, and the edge is required to
  collapse all of them to one opaque 403 — if a future caller surfaces the outcome verbatim this
  becomes an enumeration oracle for other parties' accounts and sharing arrangements, which is the
  most likely way to regress this design. Deliberate narrowing vs `isAuthorizedForAmount`: the
  legacy `account_authorizations.transaction_limit` **is** enforced on this path, because wiring
  the old behaviour to a live debit route would have made an operator-set per-transaction ceiling
  decoration. Rollback: revert the edge call site — the endpoint alone moves no money.
- **2026-08-06** — **Error-envelope disclosure: `ApiError.timestamp` now carries a real
  clock reading.** `#3874` — the shared `ApiError` envelope (openbank-libs-domain) defaulted
  `timestamp` to `Instant.EPOCH` and no call site passed it, so every error this service served
  carried `1970-01-01T00:00:00Z`. The field is now a required constructor argument, stamped
  `Instant.now()` at construction in this service's mappers. **Risk class = information
  disclosure**, and it is a deliberate, bounded increase: error responses now reveal the server's
  wall-clock time to any caller who can provoke an error, including an unauthenticated one on
  endpoints that answer 401/403 through this envelope. Assessed as acceptable — the value is
  second-resolution UTC already implied by the HTTP `Date` header on the same response, so it
  discloses nothing a caller could not already read, and it is what makes the envelope's own
  instruction ("contact support with traceId=…") actionable by letting support bind a trace to a
  moment. No new field, no new endpoint, no authorization or ingress change; the response SHAPE is
  unchanged (`string`/`date-time`), so no API-contract bump under ADR-0048. Not a timing oracle:
  the stamp is taken when the error object is built, not measured against request start, so it
  does not expose per-request processing duration. Rollback: revert; the field is
  serialisation-only and nothing persists it.
- **2026-09-21** — **Own machine identity for the welcome-bonus credit (#10486 batch 1).** `TransactionServiceRestClient` now mints its bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-account` (realm role `ROLE_API` only). transaction-service grants that principal exactly `transaction.create` by identity (`service-account-transaction-create`). **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/account-service` (`client_secret`), projected by the `account-service-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-09-21** — **Account reads admitted by named machine identity (#10486 batch 5).** `account_rest_ext.rego` adds six identity rules, one per caller that listed accounts through the shared `openbank-services` principal's `ROLE_OPERATOR` (base `operator-read-any`): analytics-sink, document, lending and party get `account.list`; billing and interest get `account.list` and `account.read`. Each principal holds `ROLE_API` only, and `AccountResource`'s RBAC already admitted `ROLE_API` on these reads, so no RBAC changes. **STRIDE-I:** `account.list` cannot be narrowed by query parameter at this layer (`/accounts/active` is the whole active book), so each rule is a real PII grant; it names one principal each, and `account_rest_ext_test.rego` asserts that another `ROLE_API` service account and the shared client with `ROLE_API` only are denied both reads (negative case run: widening one rule to a `service-account-` prefix turned two tests red). **Repudiation improves:** the decision line now names the reading service. Enforcement: `AUTHZ_ENFORCE` is on for account-service. Rollback: revert the commit.
- **2026-10-11** — **The 8443 listener no longer accepts a client certificate as a login (#12511).**
  `client-auth: required` (2026-09-20 entries above) also registers Quarkus's mTLS authentication
  mechanism, which turned any certificate the private CA had signed into an authenticated
  `SecurityIdentity`: a workload holding a fleet-CA certificate and NO bearer reached `/api/*` as a
  logged-in principal (measured: 403 from authz instead of 401). `%prod` now restricts `/api/*` to
  `auth-mechanism: bearer` (the #12506 pattern), so the certificate is transport authentication only and
  the OIDC bearer is the only identity a route or OPA sees, identically on 8443 and the plain port.
  **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every 8443 caller
  already sends its own bearer. Proven by `AccountListenerAuthParityIT` (production listener shape, real
  HTTP; 1 of 4 failing without the change, 4 of 4 with it) and gated fleet-wide by `mtls-bearer-only`.
  Rollback: revert the commit (re-opens the path).


## Delegation lifecycle ordering

The local enforcement projection accepts authority-opening events only with a positive,
monotonically increasing `lifecycleRevision`. A revisionless close remains accepted and installs a
permanent legacy tombstone; a revisionless activate/reinstate is ignored. This deliberately favors
temporary unavailability during a consumer-first rolling upgrade over resurrecting revoked access.
Recovery from a legacy tombstone is a newly issued grant, never replaying the same grant id.

## Approval-policy projection

Activation and reinstatement events now carry the grant's exact `approvalPolicy` and
`requiredApprovals` into `account_delegation_projection`. Legacy events with neither field become
`SOLO`; they never acquire a multi-party promise retrospectively. Unknown future policy strings
are retained for forward compatibility but must remain unsupported by the operation-snapshot
resolver. This slice does not count approvals and therefore does not remove delegation-service's
fail-closed rejection of non-SOLO grants. Risk class: authorization integrity. Rollout is
consumer-first (account-service migration and consumer before delegation-service producer);
rollback removes the producer fields first and may retain the additive projection columns.

## Immutable approval-group revisions

The delegation event consumer stores each complete approval-group roster under `(groupId, revision)`;
an identical replay is a no-op and different content for the same identity fails to the configured
DLQ. Operations will reference one revision and copy its eligible actors into their own immutable
snapshot, so later membership changes cannot rewrite an in-flight decision. This consumer does not
activate N-of-M by itself. Revisions arrive on a dedicated compacted, unbounded-retention topic
keyed by `groupId:revision`; its separate consumer group prevents a large bootstrap from delaying
authority-removing grant lifecycle events. Delegation-service's append-only database history remains
the reconciliation source if Kafka state is lost. Missing history fails closed. Rollout is the
producer topic and history first, then this projection, then operation enforcement;
rollback disables enforcement first and leaves both additive history tables intact for evidence.

## SCA-derived representative identity

An entity-owned savings proposal is still addressed under the entity subject, but the human
decision actor is derived only from sca-service's challenge `partyId`; no client or edge-provided
actor header is trusted. Account-service independently authorizes that actor against its local
projection of party-service mandates. The existing one-decision approval path admits only an
exact, active `SOLE` mandate with `requiredSignatures=1`. `JOINT`, unknown, inactive and legacy
incomplete facts fail closed before the one-shot challenge is consumed. This preserves the human
evidence in `WithdrawalProposal.decidedBy` and `ApprovalStore` without falsely claiming that one
signature satisfies a statutory quorum.

## Immutable withdrawal-approval snapshots

Each delegated withdrawal proposal copies the grant id, exact approval-group revision, threshold,
and eligible party ids into account-service storage. Later group edits therefore cannot widen an
already-open operation, and a changed or inactive group forces grant re-issuance before a new
operation is admitted. The proposing delegate is removed from the snapshot; admission fails closed
when the remaining roster cannot meet the threshold.

Quorum truth is the PostgreSQL decision ledger, not the Redis inbox and not a caller-supplied count.
The repository locks the proposal row, admits only a party in the immutable roster, and relies on
unique `(proposal_id, party_id)` and globally unique `sca_session_id` constraints. A rejection is
terminal; approvals keep the proposal PENDING until the configured number of distinct actors is
present. The final state transition and `SavingsWithdrawalApproved` outbox insert share the same
database transaction, preventing two concurrent final approvers from emitting twice.

SCA consumption is a separate service transaction, so every proposal response publishes distinct
approve/reject references. The device signs the chosen reference together with the proposal amount
and currency; account-service restates and compares all three at consume time. If consume committed
but the account transaction was unavailable, a retry may recover an already-consumed challenge only
after that exact signed tuple, actor, purpose and immutable proposal match. The database decision
ledger then makes recovery idempotent and prevents a duplicate vote or executable event.

The operation-inbox read model exposes aggregate progress, never the immutable roster itself. An
account owner may see all proposals on the account, a maker only proposals they created, and an
approval-group member only proposals whose captured roster includes them. Unrelated callers receive
an empty set rather than an existence oracle. One batch decision query supplies
`approvalsReceived`, `myDecision` and `canDecide`, avoiding per-row calls as corporate inboxes grow.
Migration V32 backfills the account owner into every pre-existing PENDING proposal's roster; without
that expand step, deploying the new ledger would strand legitimate SOLO proposals created by the
old writer.

Risk class: elevation of privilege and non-repudiation. Mandate events share the existing
`party-events-in` consumer so Kafka cannot load-balance lifecycle and mandate records between two
partial projections. Projection failures retain the channel's bounded retry/DLQ behavior.
Rollout is account consumer/schema first, then the party producer from ADR-0284 D3, followed by a
source-of-truth replay or reissue for existing active mandates; until that reconciliation,
corporate decisions remain unavailable rather than over-authorized. Rollback disables the
decision use first; the additive projection table may remain until its consumer is removed.

- **2026-09-06** — **Owner-only transparency view over both authorization stores** (ADR-0232,
  `GET /api/v1/accounts/{accountId}/authorizations/effective`). Read-only projection of the same
  two stores (`account_authorizations`, delegation grants) and the same active/validity filters the
  payment guard consults, so the view cannot drift from enforcement. When the customer-edge stamps
  `X-Customer-Party-Id`, ownership is re-checked here (defence in depth); a mismatch answers 404 and
  an unknown account answers an empty list, so no response distinguishes "not yours" from "does not
  exist" — no account-id existence oracle. Payload carries party ids only: no names, contact details
  or grant labels, so the endpoint cannot be used to turn an account id into a person. The
  customer-edge route is owner-only; a delegate may read the account but not this list.
  **Risk class:** confidentiality (bounded to party ids of parties the owner already transacts
  with); no money mutation, no new principal, no new service-to-service edge. Rollback: remove the
  route; enforcement is unchanged because the guard never reads this projection.
- **2026-09-08** — **Term-deposit openings record the governing terms version** (#9044), no new
  route, caller, edge or privilege. `POST /api/v1/accounts` for `TERM_DEPOSIT` now carries a
  required `termsVersion`/`termsUrl`/`termsEffectiveFrom` triple, persisted on the account row
  (V24; CHECK NOT VALID, existing deposits stay NULL — no backfill, a historical deposit must not
  gain terms it never showed the customer). The values are resolved server-side by the
  customer-edge from the product catalogue's currently-effective terms, and a client-supplied
  `termsVersionShown` mismatch answers 409 there, so a terms rollout can never bind a customer to
  a document they were not shown. The record is audit data: it is written once at opening, never
  mutated, and read back in the account response. **Security-relevant half:** the triple is
  evidence, not input to any authorization or money decision, so forging it requires the caller to
  already hold the open-account privilege; the 409 comparison happens at the edge against the
  catalogue of record, not against client-supplied truth. **Risk class:** accountability /
  non-repudiation hardening; no money mutation, no new principal, no new service-to-service edge.
  Rollback: drop the three columns; openings of other account types are unaffected.
- **2026-09-17** — **New automatic opening path: business current account at digital onboarding**,
  no new route, caller, edge or privilege. `PartyEventConsumer` now opens one `PENDING_ACTIVATION`
  CURRENT account on the Business Current Account product (EUR) for a `PARTY_CREATED` whose
  `partyType` is COMPANY or SOLE_TRADER. **Who can trigger it:** only a party-service
  `PARTY_CREATED` on the existing `party-events-in` channel; nothing reachable over HTTP. It is
  behind `openbank.account.onboarding.open-business-accounts`, **default false** — production keeps
  operator-opened business accounts; only the sandbox manifest turns it on. The account is inert
  until the existing party-ACTIVE reconcile (KYC+AML two-key gate) activates it, exactly like
  retail. A business account never receives the retail welcome bonus. **Risk class:** integrity of
  account opening (a forged party event could open an inert account); no money mutation, no new
  principal. Rollback: set the flag false; already-opened accounts are ordinary accounts.
- **2026-09-19** — **The business current account is also opened on party ACTIVATION**, no new
  route, caller, edge or privilege (#10372). A COMPANY / SOLE_TRADER party that reaches `ACTIVE`
  (a `KYC_STATUS_CHANGED` / `PARTY_UPDATED` with `status: ACTIVE` on the existing `party-events-in`
  channel) with no CURRENT account now gets the same business account `PARTY_CREATED` would have
  opened: same product, currency, `PENDING_ACTIVATION` start, and the **same idempotency key**
  `onboarding-business-account-<partyId>` plus the existing-CURRENT check, so the two paths and any
  replay can never open two. The existing activation pass then activates it. This self-heals business
  parties created before account-service opened business accounts, which otherwise needed an operator
  to hand-call APIs. **Who can trigger it:** only party-service, and only on the two-key gate result;
  still behind `openbank.account.onboarding.open-business-accounts` (**default false**, sandbox only).
  INDIVIDUAL and TRUST parties are untouched by this path. **Risk class:** integrity of account
  opening (a forged ACTIVE event for a business party could open and activate an account; the
  mitigation is unchanged — only party-service publishes the topic over mTLS + KafkaUser ACLs); no
  money mutation, no welcome bonus, no new principal. Rollback: set the flag false.
- **2026-09-19** — **Business-account catch-up (new outbound read: account-service → party-service)**
  (#10372). `BusinessAccountCatchUp` (suspend `@Scheduled`, ~30 s after start then every 15 min) pages
  party-service's existing `GET /api/v1/parties?status=ACTIVE` (`ROLE_API`, OIDC client-credentials) over
  party-service's private-CA mTLS listener (8443, client cert `account-internal-tls`), and for every ACTIVE
  COMPANY / SOLE_TRADER with no CURRENT account opens and activates the business account through the same
  `BusinessOnboardingAccount` the event path uses (same idempotency key, so a race or replay yields one).
  It makes the outcome independent of deploy order: a party that became ACTIVE before this service could
  react gets no second event. **Who can trigger it:** nobody over HTTP; its input is party-service's
  register, read-only. Behind BOTH `open-business-accounts` and `business-catch-up.enabled` (default
  false, sandbox on). Only id, type, status and legal name are bound from the response. **Risk class:**
  integrity of account opening (a compromised party-service could list a forged ACTIVE business party —
  the same trust already placed in its events); no money mutation, no bonus. Rollback: set the flag false.
- **2026-09-19** — **New inbound edge: aml-service → account-service over a new private-CA mTLS listener**
  (8443, client auth REQUIRED, TLSv1.3; server cert `account-service-internal-tls`), the same shape as
  party-service. HTTP/8100 stays for existing callers. The only caller on 8443 is aml-service
  `PartyResolutionScheduler` (#3413), reading `GET /api/v1/accounts/{id}` (`account.read`) as the shared
  `service-account-openbank-services`, which `account_rest_ext.rego` already admits for `account.read`
  only — no policy change. Before this, aml had no `ACCOUNT_SERVICE_URL` and dialled localhost, so the
  edge existed in code but never reached this service. **Risk class:** confidentiality of account
  reads (party id of an account) to a compliance service; no mutation, no new action. Rollback: drop
  the listener env and the aml env var.

- **2026-09-20** — **New outbound edge: sca-service over private-CA mTLS (8443), plus a bearer this
  client never sent.** `SavingsProposalService`'s SCA approval reaches
  `sca-service.sca.svc:8443` (`GET /api/v1/sca/challenges/{id}`, `POST /{id}/consume`) with the new
  CLIENT certificate `account-service-client-tls` (`%prod` TLS bucket `sca-authority`, TLSv1.3) —
  distinct from `account-service-internal-tls`, which is this service's own SERVER certificate for
  its 8443 listener (#10380). Previously `SCA_SERVICE_URL` was unset in gitops and the client
  dialled `localhost:8110`, so the approval never left the pod (#10383). **Second defect fixed in
  the same change:** `ScaServiceRestClient` registered only `SyntheticTaintClientFilter` and not
  `OidcClientRequestReactiveFilter`, so it carried **no Authorization header** — unlike all three
  sibling clients in the same package. Both upstream methods are
  `@RolesAllowed("ROLE_API","ROLE_OPERATOR","ROLE_ADMIN")` + `@Authorize`, so supplying only the URL
  would have converted a connection refused into a 401. The filter is now registered, and
  `sca_rest_ext.rego`'s `service-sca-shared-client-m2m` rule already admits
  `service-account-openbank-services` for `scaChallenge.read` and `scaChallenge.consume`, which
  `rules.yaml` `four_eyes.exemptions` exempts for that principal — no policy change.
  **Risk class:** integrity of savings-withdrawal SCA approval (a challenge consume is a
  state-changing call on the SCA aggregate, not a money movement); the transport is now mutually
  authenticated and the caller now proves its identity where before it proved nothing. Rollback:
  drop `SCA_SERVICE_URL` and the `sca-tls` volume; the filter registration is inert while the
  request cannot leave the pod.

- **2026-09-20** — **Namespace note, not a change to this service.** `product-catalog` shares the
  `accounts` namespace and component directory, and it gains a parallel private-CA mTLS listener on
  8443 (server cert `product-catalog-internal-tls`, client auth REQUIRED, TLSv1.3) for
  interest-service and lending-service (#10383). The regenerated
  `accounts/network-policies.yaml` therefore admits the `interest` and `lending` namespaces to
  **product-catalog's own pod selector on 8443** — account-service's own ingress allow-list, ports
  and workload are untouched, and no new principal, action or data path reaches account-service.
  **Risk class:** none for this service; the confidentiality and integrity considerations belong to
  product-catalog's catalog reads. Rollback: drop product-catalog's listener env and the two caller
  env vars.

- **2026-09-20** — **Correction, and the fix: the 8443 listener's client-certificate validation was
  declared but not in effect.** Earlier entries describe this listener as "client auth REQUIRED".
  That posture was expressed only as the container env `QUARKUS_HTTP_SSL_CLIENT_AUTH`, and
  `quarkus.http.ssl.client-auth` is a **build-time** property: Quarkus fixes it into the image at
  build time and ignores a differing runtime value (it says so in the boot log). The deployed
  listener therefore ran with the default, `none` — server-authenticated TLS, encrypted in transit,
  but the caller's certificate was not demanded or validated. The transport-confidentiality claims in
  the earlier entries hold; the caller-authentication half did not, and those entries should be read
  with this one. Completed here by setting `quarkus.http.ssl.client-auth: required` in this service's
  `application.yaml`, the file the image is built from, so the value is baked rather than injected;
  the gitops env is kept in the same spelling so manifest and image cannot disagree. Every declared
  caller of this listener already mounts a private-CA client certificate and names it on its
  rest-client, so no caller changes posture. **Risk class:** authentication of east-west callers —
  restored to what the design always stated. Rollback: revert the property (and expect the listener
  to return to server-only TLS).

- **2026-09-27** — **ApprovalResource migrated onto ApprovalEndpointSupport (#10917/#11031/#11061),
  no wire change.** The maker-checker four-eyes endpoints (`GET .../approvals`,
  `PATCH .../approvals/{id}`) now delegate their body — limit clamping, the null-body-is-400
  guard (#3029), unknown-id-is-404, checker-identity resolution and the self-approval refusal — to
  the shared `ApprovalEndpointSupport` (libs-runtime). Only the `@Path`/`@RolesAllowed`/
  `@Authorize` annotations and the Quarkus resource class stay per-service. Paths, roles, status
  codes and JSON field names are unchanged; ApprovalResourceMappingTest (since replaced by the shared `ApprovalEndpointConformance` suite) covers the mapping.
  **Risk class:** none — response-plumbing de-duplication only; the self-approval check (a maker
  cannot approve their own request) is preserved verbatim in the shared implementation, and a
  maker-cannot-approve-own test exists for this service. Rollback: revert to the inline
  implementation this PR replaces.

- **2026-09-26** — **Exception-mapper collision removal (#10923 / #10911), 401 message text
  changes.** Only the local QuarkusUnauthorizedExceptionMapper mapper for `UnauthorizedException`
  (deleted by this PR — no longer present in tracked source) is removed here; it duplicated
  libs-runtime's own
  `UnauthorizedExceptionMapper` (#8993), which is the #526 non-deterministic-dispatch collision
  this closes. The `AuthenticationFailedException`
  (401) and `ForbiddenException` (403) mappers stay service-local — libs-runtime has no mapper for
  those two types, so removing them would fall back to Quarkus's plain-text body (#8803/#8875);
  they are unchanged by this PR. New 404/409 base classes
  (`com.openbank.libs.domain.error.ResourceExceptions`,
  `com.openbank.libs.api.error.CommonExceptionMappers`) are added to `openbank-libs` in this PR but
  no service, including this one, has migrated to them yet — `ExceptionMappers.kt` here still
  declares all of its own 404/409 mappers. **Wire contract: status code, `code` and envelope shape
  are unchanged on every path; the fixed `message` string for the `UnauthorizedException` case
  changes from `"Unauthorized"` to libs-runtime's `"Authentication required"`** — verified by
  `SecurityAbortExceptionMapperTest` and the shared-library `ResourceExceptionMappersTest`. No
  openapi/pact impact: the message is not part of any schema or pact matcher. **Risk class:**
  none — response-plumbing de-duplication only; `AuthorizeInterceptor`, OPA policy evaluation and
  the Keycloak token validation path are untouched. Rollback: restore the deleted
  QuarkusUnauthorizedExceptionMapper class; no data or config migration involved.

- **2026-09-27** — **Exception-mapper consolidation (#10911/#11059 phase 3, money-path), no wire
  change.** AccountNotFoundExceptionMapper/AccountUpdateConflictExceptionMapper — deleted: no
  declaration remains (both names still appear in comments elsewhere, e.g.
  `CommonExceptionMappers.kt`, which document the deletion rather than contradict it).
  `AccountNotFoundException`/`AccountUpdateConflictException` now extend
  `com.openbank.libs.domain.error.ResourceNotFoundException`/`ResourceConflictException`, handled
  by libs-runtime's `ResourceNotFoundExceptionMapper`/`ResourceConflictExceptionMapper` (added,
  unused, by #10923). Both exceptions keep their own domain-specific `code`
  (`ACCOUNT_NOT_FOUND`/`CONCURRENT_MODIFICATION`) via the base class's `code` constructor
  parameter, so status, `code` and `message` are byte-identical to the deleted mappers' output —
  verified by `AccountExceptionMapperEquivalenceTest`. Only `traceId`'s source changes (random UUID
  → the correlation MDC), which #10911 phase 1 established is not part of the wire contract.
  `AuthorizationNotFoundExceptionMapper`/`AuthorizationNotOnAccountExceptionMapper` are
  DELIBERATELY left alone: both render a shared, fixed message
  (`"Authorization not found on this account"`) rather than `exception.message`, to avoid an
  existence oracle across accounts — migrating to the lib base (which renders `exception.message`)
  would leak that distinction onto the wire. **Risk class:** none — response-plumbing
  de-duplication only; no endpoint, authorization or booking logic changes. Rollback: restore the
  deleted mapper classes and revert the exception base classes.

- **2026-09-29** — **N-of-M withdrawal approvals and group-change refusal (#9430).** Account-service
  projects immutable approval-group revisions (V31) and snapshots the grant's pinned revision,
  threshold and eligible approvers onto each withdrawal proposal (V32). N-of-M grants only exist when
  delegation-service's `openbank.delegation.n-of-m-enabled` flag is on (default false); with it off no
  N_OF_M grant reaches this projection and every proposal keeps the single-owner SOLO path, whose
  exact SOLE-mandate check for business owners is unchanged. When a grant's group has since been
  deactivated or revised (revision or threshold differs from the grant's pin), a new proposal is
  refused with "approval group changed; the grant must be reissued" — a group edit never silently
  re-scopes an issued grant or an open proposal. Risk class: elevation of privilege / tampering.
  Decision SCA linking is split by policy. An N_OF_M proposal is STRICT: the decision challenge
  must carry `SavingsWithdrawalScaReference.of(proposalId, approve)` plus the amount and currency,
  or an approve could be counted from a challenge the device signed as a reject. A SOLO proposal
  keeps main's behaviour: a challenge carrying no linking is accepted, and any field it does carry
  (reference, amount, currency) must match exactly and is restated on consume
  (`DecisionScaBindingTest`).
  Rollback: disable the delegation flag first; V31/V32 are additive.
- **2026-10-01** — **Idempotency keys scoped per service and caller.** The create endpoint now
  claims its `Idempotency-Key` through `IdempotencyScope("account-service", <authenticated principal>)`, so
  the Redis record lives under `idempotency:v2:account-service:<sha256(principal)>:<key>`: the same key sent
  by another principal, or reaching another service on a shared Redis, is a different key and never
  replays this caller's stored response. The key is validated (1-128 chars of `[A-Za-z0-9._:-]`,
  otherwise 400); a record without a fingerprint or with an undecodable status is never replayed;
  a response above `openbank.idempotency.max-response-bytes` is not stored and a retry answers 409.
  During the deploy window a same-fingerprint request still in flight under the previous unscoped
  key answers 409 IN_PROGRESS, and a completed one answers 409 rather than replaying it. No new
  endpoint, caller, privilege or event. Rollback: revert (records under the scoped keys expire
  within the 24 h record TTL).

## 2026-10-04 — Staged Envoy Gateway public edge (ADR-0324 Phase 4)

`/api/v1/accounts` remains served through `accounts-api` on ingress-nginx while the new
HTTPRoute is staged. The generated `account-service-ingress-allow-list` additionally admits
`envoy-gateway-system` on TCP 8100; the nginx peer stays in place. This adds an internal
network ingress peer now, and a public proxy path only after the shared Gateway listener,
its connection policy and the DNS cutover are verified. Account-service still performs its
own OIDC and OPA checks; neither the caller principal nor an account mutation grant changes.

**D1 residual risk at cutover:** nginx's `limit-connections: 10` capped concurrent
connections per client IP. Envoy Gateway has no equivalent. The staged route retains a
per-client request rate of 20/s and adds a per-backend circuit breaker; the listener-wide
connection limit belongs to the separate listener change. One slow client can consume more
than ten connections and compete with other account clients for that shared limit. Keep DNS
on nginx until the listener policy and 401/429 behavior have been checked on the Gateway
address. Rollback is the coordinated DNS switch back to nginx; its Ingress and network
allowance remain until Phase 5.


## Pension integration boundary (ADR-0334/0335, #12435)

**Account ownership verification.** This integration adds the `pension` namespace to `account-service-ingress-allow-list`.
That grants namespace-wide network reachability to the selected provider pods; it does not
restrict traffic to one workload and does not grant an application action. The pension REST
client uses its own `openbank-pension` client-credentials identity for `POST /api/v1/accounts/ownership-verifications`.

**Threat and required controls.** The response is an ownership decision for the requested party and account, not permission to move funds. A caller must not obtain unrestricted account enumeration through this edge.
Compromise of any admitted namespace workload is therefore a network threat, while compromise
of the pension client credential reaches whichever actions its provider authorization permits.
Keep token validation, identity-scoped authorization and the provider's domain checks enabled.

**Rollout dependency and proof limits.** The integration depends on #12419 for scoped downstream
authorization; the allow-list change alone does not prove that grant is deployed or correct.
Review the corresponding provider grant and negative caller/ownership tests before enabling
this integration. Consumer contracts pin request/response shape; they do not prove a live token
or account entitlement. No live deployment verification is claimed by this documentation update.
## 2026-10-09 — Ownership-verification projection for pension-service (ADR-0335 D2)

New endpoint `POST /api/v1/accounts/ownership-verifications`, under a new action
`account.verifyOwnership`. It is granted to one machine identity,
`service-account-openbank-pension` (ROLE_API), by `service-pension-account-verify-ownership`.
Staff keep the action through `operator-account-write`. Pension is **not** granted
`account.read`, `account.list` or any write.

- **Information disclosure:** the answer is exactly `{owned, active}`. An unknown IBAN and
  another party's IBAN both answer `owned=false, active=false`, and another party's account
  status is never revealed. No balance, product, holder name or account id is returned. The IBAN
  travels in the request body, so it stays out of access and ingress logs. A stolen pension
  credential yields a membership oracle for (IBAN, party) pairs the attacker already holds. It
  cannot enumerate accounts, and per-call audit makes a sweep visible.
- **Elevation of privilege:** the shared `service-account-openbank-services` and
  `service-account-openbank-edge` identities, every other service account, and an `AI_AGENT`
  presenting the pension id are all denied. `account_rest_ext_test.rego` pins this.
- **Repudiation:** each verification emits an `AuditEvent` with the calling principal as actor
  and the claimed party as subject. The verdict goes in the payload; the IBAN never does.
- **Tampering:** none. The endpoint is read-only.

Tests: `OwnershipVerdictTest`, `AccountOwnershipResourceTest`, `AccountOwnershipVerificationIT`
(real HTTP: route served, exact body, indistinguishable negatives, 400 not 500, 401 anonymous).


Update the same day (ADR-0335 D2a): when `owned` is true, the answer also carries `accountId`, for
the caller that binds a mandate to the account (#12387). It is never present for an unknown or
foreign IBAN, so the no-oracle property holds. A second declared caller,
`service-account-openbank-sdd`, verifies the debtor party of a scoped mandate initiator (D6).
Every other identity is still denied (`account_rest_ext_test.rego`).


### Pension client identity prerequisite (ADR-0335)

The scoped pension ownership projection requires a token issuer that can mint the
`openbank-pension` service-account identity. Both committed realm definitions now
carry the same client and service-account user as the active pension integration
(#12435), with only `ROLE_API` and the existing `catalog:read` client scope.
Interactive login flows remain disabled. This establishes a reviewable issuer
configuration prerequisite; it does not prove the live realm was imported, that
credential material was supplied, or that a deployed token matches the policy.
The account ownership projection still returns an account identifier only for an
active account owned by the supplied party. A compromised pension credential can
invoke its scoped projection; it does not acquire shared operator or compliance
roles. Realm import and credential delivery must be verified before deployment.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.
- **2026-10-25** — **Account opening pins the published product revision, fail-closed (ADR-0341 D1, ADR-0352 phase 3, #668).** Opening now calls product-catalog twice (v1 product lookup and v2 `GET /api/v2/legacy-products/{productId}/published-revision?effectiveAt=<openedAt>`) under the shared `read` resilience profile (ADR-0321; idempotent GETs, 4xx returned not retried, circuit breaker), with the existing `openbank-services` bearer. **Boundary change:** the catalog moved from fail-open reference data to a hard dependency of opening — an unreachable catalog now refuses with 503 `PRODUCT_CATALOG_UNAVAILABLE`, a product with no published revision with 422 `PRODUCT_REVISION_NOT_PUBLISHED`, both before any write. **STRIDE:** *Tampering* — a forged or wrong revision cannot be pinned by a caller: the revision is resolved server-side from the catalog, never from the request; the adapter re-checks `state == PUBLISHED`; the pin is immutable in the database (`trg_accounts_product_revision_pin_immutable` refuses any change, any writer). *Spoofing* — a catalog response is trusted on the strength of the service-to-service TLS + bearer as before; the signed IR hash is recorded (`product_revision_ir_hash`) so a later consumer can verify the revision it loads against the signature (ADR-0352 §4), but account-service does not verify signatures itself. *Denial of service* — a catalog outage now blocks openings (not postings, not existing accounts); bounded by the circuit breaker and visible as `openbank_account_product_revision_pin_total{outcome="catalog_unavailable"}`; onboarding openings from Kafka retry then dead-letter for replay. *Repudiation* — the pin and `pinnedAt` (injected clock, equals `openedAt`) are on the row and on `AccountCreated`, which now commits through the account outbox in the opening transaction (it was a post-commit direct send, which could lose the event). *Information disclosure* — the pin carries no personal data; `AccountCreated` payload is otherwise unchanged. **Residual risk:** accounts opened before V33 have no pin and are not backfilled by this change (`openbank_account_product_revision_unpinned`; backfill plan in the service docs, 04-data). Rollback: revert the commit; V33 columns are additive and ignored by earlier binaries.


### Account-owned published catalog reads

Product and published-revision GET clients select the named account m2m client. The issuer
configuration adds only the existing `catalog:read` scope to that client; no staff role or
publish scope is added. Catalog maps the verified scope to its read role. The OPA grant
requires the current PEP's verified service-account marker and matching `openbank-account`
client identity, plus the read role, and grants only `catalog.read`. Missing or contradictory
identity markers, other clients and catalog write actions remain denied. Catalog unavailability
or authorization refusal still fails account opening closed. Source configuration does not
establish that the live issuer was reconciled. Rollback removes this read grant and scope and
reverts the client selection; no account pin or migration is changed.

## Listener authentication follow-up (#12511)

The production API permission requires an OIDC bearer on HTTP and client-certificate TLS, including
a future route without a security annotation. Exact GET-only service info/config remain public and
management health remains on its separate interface. Production-profile real HTTP/TLS tests cover
these exceptions as well as annotated and unannotated API bearer parity. This candidate is not a
deployed enforcement claim; money-path review and staged runtime verification remain required.
Rollback restores the previous API permission and its certificate-only identity risk.

## 2026-10-17 - Pension-fund read of one published catalog revision (ADR-0341)

Trust-boundary change: the `product-catalog-ingress-allow-list` network policy in the `accounts`
namespace gains the `pension-fund` namespace, and `product_catalog_rest_ext.rego` gains the reason
`service-pension-fund-catalog-read`. pension-fund-service reads ONE immutable, PUBLISHED catalog
revision by id (`GET /api/v2/revisions/{id}`) to pin a new fund's management fee.

- **Spoofing / elevation:** the grant is limited to action `catalog.read` and to the named
  machine identity `service-account-openbank-pension-fund` that also carries the
  `CATALOG_SCOPE_READ` scope. The current PEP must supply `service_account=true` and the
  matching verified client id; absent/null markers do not gain a legacy name fallback. The scope
  alone does not suffice; no other caller gains anything.
  `catalog.author`, `catalog.publish` and the approval decisions stay unreachable for it
  (`product_catalog_rest_ext_test.rego` pins the negatives).
- **Tampering:** read-only, immutable revision; the caller fails closed unless the revision is
  PUBLISHED with the expected schema, so a mutable or draft value can never price a fund.
- **Information disclosure:** a catalog revision is product configuration, not customer data.
- **Denial of service:** the edge adds one low-rate caller on a create-time path; NAV, register
  and reporting never call the catalog, so a catalog outage cannot stall unit accounting.
- **Residual:** the ingress rule is namespace-wide for `pension-fund`; mTLS client identity and
  the OPA named-caller check are the effective limits.

- **2026-11-07** — **OpenBao TLS leg and dedicated identity for product-IR signing (ADR-0352, #15113) (product-catalog, accounts namespace — the publish-path signer).** New transport, no new authority: the OpenBao Transit leg moves from `http://…:8200` (never reachable, the client refuses http) to OpenBao's TLS-only listener `https://openbao.vault.svc:8203`, certificate from ClusterIssuer `openbank-ca`; the client trusts ONLY the PEM CA named by `openbank.catalog.ir-signing.openbao.ca-file` (a mounted `ca.crt`), not the JVM's public roots, so a public CA cannot vouch for the OpenBao endpoint (**S/T**, `OpenBaoTransportTrustTest` holds both the accept and the reject case). The workload now runs as a dedicated ServiceAccount `accounts/product-catalog`, and OpenBao's kubernetes-auth role `product-catalog-ir-signing` binds to that SA and namespace only, 10-minute tokens, policy `product-ir-sign` (`update` on `transit/sign/product-ir-publish`, nothing else) — so another pod in the namespace cannot log in as this service (**E**). The Transit key is ed25519, non-exportable, no plaintext backup, deletion disallowed, and no workload policy can create, rotate or read it (**T/R**). The mode stays `disabled`; enabling it is a separate change. **Residual:** the TLS listener terminates in-pod and OpenBao re-reads its certificate only on restart or SIGHUP, which nothing sends today — `renewBefore 720h` renews the Secret, not the running listener, so a pod that outlives the 90-day certificate serves an expired one; a reload (or an expiry alert on the served certificate) is required before any consumer leaves mode `disabled`; OpenBao does not require a client certificate on 8203 — authentication is the kubernetes-auth token. Rollback: revert; the key is left in place (inert without the roles).

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-11 - Account standing and party-standing propagation (ADR-0374 D4)

**Change.** `AccountResponse` carries `standing` (`mayDebit`, `mayCredit`, `reason`), and a party
that becomes `SUSPENDED` or `CLOSED` has every `ACTIVE` account it owns frozen by
`PartyEventConsumer` through `PartyStandingService`. `accounts.freeze_origin` (V34) records who
placed a freeze: `OPERATOR` or `PARTY_STANDING`. A party that is `ACTIVE` again lifts only the
`PARTY_STANDING` freezes.

| Threat | Vector | Mitigation |
|---|---|---|
| **E**oP | A suspended or AML-blocked party keeps paying because nothing told its accounts | The party status event freezes the accounts; `standing.mayDebit` is false on the lookup the rails use. Covered by a real-database integration test through the real consumer, added with this change; it is not cited by name here until it has a result on `main` |
| **E**oP | A party event lifts a freeze an operator or a control placed | Only `freeze_origin = PARTY_STANDING` is lifted. A row frozen before V34 has no origin and is treated as an operator freeze. An operator freezing a party-frozen account takes the freeze over |
| **T**ampering | A forged or replayed `ACTIVE` party event unfreezes accounts | The topic is written by party-service only (broker ACL). It can lift only party freezes, never an operator freeze. See the residual risk on ordering below |
| **I**nfo disclosure | The standing reason tells the customer they are under AML review | The reason is `ACCOUNT_FROZEN` for every freeze; the origin is not exposed. No customer notification is sent for a party-standing freeze |
| **D**oS | A party event that cannot be applied is dropped and the accounts stay usable | The failure propagates to the consumer's bounded retry and then the dead-letter topic; it is never swallowed |
| **R**epudiation | No record of why an account froze | `AccountStatusChanged` carries `reason = PARTY_<status>` and the row carries the origin |

**Residual risks.**
- Ordering rests on the party topic's per-key order. A dead-lettered `ACTIVE` event replayed after
  a later `SUSPENDED` would lift the party freeze until the next status event. The event time is
  not yet compared with the last applied one.
- Between the party's suspension and the event being consumed the accounts are still `ACTIVE`.
  Rails that must not rely on that window need the party's standing as well (ADR-0374 step A on
  the rails reads account standing only).
- `MERGED` parties are not frozen here: what happens to a merged party's accounts is decided by
  the merge flow, not by this consumer.
- Rolling the binary back after V34: drop `chk_accounts_freeze_origin` first, or an old binary's
  unfreeze of a party-frozen account is refused by the constraint.

## 2026-11-13 — Delegation authority facts for the admission chain (ADR-0375 D1)

New read-only endpoint `GET /api/v1/accounts/{accountId}/delegation/authority-facts`, under the
EXISTING action `account.read` and the same role set as
`delegation/payment-authorization` — no new OPA action, so no `rest.rego` change and no bundle
restamp rides along with it. It returns every ACTIVE, in-window, ACCOUNT-scoped grant held by
`partyId` whose grantor owns the account: grant id, grantor, capabilities and validity window.

**Why a facts endpoint when a verdict endpoint already exists.** `delegation/payment-authorization`
hard-codes `PAYMENT_ONLY`. The admission chain's authority step is a pure function whose capability
is an argument, and a caller handed a verdict cannot ask about the capability its own action names
— the defect ADR-0375 D7 was opened for. The alternative, six rails each keeping a projection of
`delegation-events`, is the shape where two copies of a rule drift and the money-path copy is the
stale one.

- **Information disclosure:** the response names only grants held by the `partyId` the caller
  already asked about, over the one account it already named. An unknown account answers `200` with
  an empty list, never `404`, so the endpoint is not an existence oracle; an account that exists but
  has no grant for that party is indistinguishable from one that does not exist. No balance, holder
  name, product or IBAN is returned. A party's grants over OTHER accounts are unreachable: the
  account is a path parameter and ownership of the grant is re-checked against that account's owner.
  A stolen service credential yields, per call, the grant set for one (account, party) pair the
  attacker must already name. Per-call audit makes a sweep visible.
- **Elevation of privilege:** the grantor must own the account (`issuedBy(account.partyId)`), so a
  projection row naming a stranger's account returns nothing — the same guard the payment-authority
  path applies, and the reason it exists. Resource type is pinned to `ACCOUNT`, so a
  `SAVINGS_GOAL` grant cannot be read as account authority. `partyId` is a query parameter and
  deliberately NOT `X-Customer-Party-Id`: that header is the fleet's ownership guard and would 404
  the very delegate this endpoint answers about, so the caller must resolve the subject from its own
  authenticated identity and never from a customer request body.
- **Tampering:** none. Read-only, no write path, no state.
- **Repudiation:** the facts carry the grant id and grantor precisely so that a rail's ALLOW can
  name the grant that permitted the debit. A grant is revocable, so nothing after the fact can
  reconstruct which one was live when the money moved; the chain's evidence now records it
  (`grant_id`, `grantor_party_id`).
- **Denial of service:** read-only and indexed by the existing projection lookup. A rail that cannot
  reach this endpoint must raise `StepOutcome.Unavailable`, which the chain maps to HOLD for
  outbound money — never to a refusal, and never to an allow. The shared helper
  `DelegationAuthorityFacts.outcome` decides the OWNER case before it looks at the lookup at all,
  so an account-service outage does not hold an owner's own payment.

**Stated gap, not a discovered one.** These facts are grants only. The legacy
`account_authorizations` arm that `authorizeDelegatedPayment` still ORs in is absent, so a party
permitted solely by a legacy row would be refused by a rail deciding from these facts. That
divergence is already measured by the dual-run disagreement counter rather than being found later
from a refusal, and no rail binds the authority step yet — this endpoint has no production caller
on the day it ships.

Tests: `DelegationAuthorityFactsTest` (wire mapping, unreadable validity window, unavailable
never becoming a refusal, owner allowed through a failed lookup),
`DelegatedDebitAuthorityTest` (the ALLOW names the permitting grant, a refusal names none).
Rollback: revert the commit; nothing is migrated and nothing calls the route.

## 2026-11-14 - tax-reporting-service caller wired in the deployed manifest (#16074)

The network policy now admits the `tax-reporting` namespace, and tax-reporting-service's manifest names `ACCOUNT_SERVICE_URL=https://account-service.accounts.svc:8443`. The caller and route are not new. The read is the CRS/FATCA `/active` roster under `service-account-openbank-tax-reporting` (ROLE_API), already admitted and tested in `account_rest_ext.rego`. Before this the client config never bound (it was nested under `kafka:`, #16056), so the edge existed only on paper. Transport is the private-CA mTLS listener: client cert `tax-reporting-internal-tls`, server hostname verified, bearer-only auth permission (#12511), so the certificate is transport auth and never an identity. Residual risk: none new. The ingress allow-list widens by one namespace, and authz still pins the principal id.

## ADR-0380 B2: Transaction booking-context reader

Transaction now reads Account by id with its named `openbank-transaction` M2M identity to pin the authoritative immutable bank/establishment/host/mode before payment persistence. The OPA grant allows account.read only, with no list or lifecycle writes. The existing Account response carries other account metadata, so compromise of that credential is a confidentiality risk; the adapter exposes only id and booking context and records no customer payload. Returned id must match the requested account. Unknown attribution blocks a branch pair, and reader failure blocks a new write. This grant does not approve a country or authorize a payment. Independent security/GDPR review remains required.

## Market restrictions on account commitment (ADR-0380)

| Threat | Control | Evidence |
|---|---|---|
| A caller opens an account for an offering restricted to another market | Resolve the published catalogue revision using the product ID. Compare explicit offering countries with the service's existing Czech route before persisting the account. A malformed catalogue country code makes the revision `Unavailable` (503), never a caller error. | `ProductRevisionMarketTest`, `ProductCatalogAdapterTest` |
| A pending account activates after its offering is no longer available on the route | Re-read catalogue scope before activating pinned pending accounts. Refuse catalogue lookup failure, a changed offering or a foreign-only scope before the state transition is persisted. | `AccountServiceLifecycleTest` |

The domestic check uses catalogue distribution metadata. Earlier unscoped catalogue responses and
unpinned historical pending accounts use the domestic compatibility path. The passport account path
requires authoritative facts from the applicable country pack before any FOS or branch launch.

### Passport admission and retry

- A caller can pass a grant reference. Catalogue verifies the named account-service identity
  and independent subject evidence before admission. The reference alone grants nothing.
- A durable intent pins the exact operation before catalogue consumption. A retry can recover
  only that receipt. Account writes and activation outbox events commit atomically.
- A pending activation is tied to its account version. Changing the account cannot reuse an
  earlier receipt to activate a different state.

- Recovery claims a bounded batch with a database lease and checks for the same consumed receipt.
  If it is absent, recovery reads the current party under the original ID and runs fresh sanctions
  screening of the registered name. Account creation requires the exact catalogue admission.
  Duplicate runners reuse the account ID and binding. The account transaction clears the queued
  details, which omit the holder name and raw screening evidence.

### ADR-0380 B2 account book

Booking context is obtained only from the exact consumed catalogue receipt under the named M2M identity. Freeze
its complete bank/establishment/host/mode tuple in SQL and preserve it through outbox/recovery/lifecycle changes.
An activation with different context fails before status change. Existing null history is not silently assigned.
No raw identity evidence or national identifier is added. Branch opening remains TEST-only pending wider B2 and
country launch evidence. The lower catalogue migration prerequisites must be deployed before V22.

### ADR-0394 D6 offering axes on the account booking context (V38)

The operating model and distribution arrangement become reference tables referenced by FK, and the
host-differs-from-home rule reads a single-row `booking_entity_home` table instead of a literal. New
tampering surface: whoever can write those tables changes what the database admits. They are written
only by migrations under the service's own database role; no endpoint, port or event reads or writes
them, and the catalogue receipt still decides admission before the row is written, so the database rule
is a second fence, not the first. The tuple frozen in SQL now also covers `booking_distribution_arrangement`
(existing contexts backfilled `DIRECT`, the only arrangement that existed) and `booking_programme_id`
(always NULL until partner programmes exist). No tenant or entity column, no new identity data.
Rollback: forward-fix migration restoring the V37 function and CHECK.

## 2026-11-18 - IBAN check digits from the shared libs-domain generator (#16748)

`IbanGenerator` computed ISO 7064 check digits with its own copy. It now uses
`IbanCheckDigits.build`, which computes them once for the platform and re-validates the result
through `Iban`. Generated IBANs are byte-identical (`IbanGeneratorTest` unchanged and green);
the gain is that a spec fix in libs-domain reaches every account opened. No new caller, grant,
data class or endpoint. Residual risk: none new. Rollback: revert.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-01 — Customer scope decided by the verified caller (#17843)

**Spoofing / elevation.** `AccountResource` skipped its owner check whenever `X-Customer-Party-Id` was absent, so a customer-acting caller that dropped the header (an edge bug, a new edge route, or a compromised edge) read and changed any account its OPA grant reached. Each customer-scoped route now passes `CustomerContextResolver.scope(...)` into `ownershipRefusal`: a token whose verified `azp` is a customer-acting client (`openbank.authz.customer-acting-clients`, default `openbank-edge`) without the header resolves to `CustomerScope.MissingCustomer` and gets 404. `AuthorizationResource.effective` answers 404 the same way and refuses a customer-scoped read of an account with no owner entry. Only `azp` decides, never `preferred_username`. Staff and named machine readers without the header are `CustomerScope.Unscoped` and keep their OPA-decided reach. **No new endpoint, caller, grant or data flow** — access only narrows. Exposure before the change: none demonstrated (customer-edge stamps the header on every call into this service; customer-realm tokens are not accepted here). Residual risk: a customer-acting client missing from the configured list is treated as staff/machine — the list is one library default, and an empty list fails the boot. Tests: `AccountCustomerScopeTest`, `CustomerContextTest`. Rollback: revert.

## 2026-12-05 — Party list and IBAN search bound to the customer scope

- **Threat (Information disclosure, Spoofing):** `GET /api/v1/accounts?partyId=` and
  `GET /api/v1/accounts/search` did not consult `CustomerContextResolver`, so a customer-acting
  caller chose the party (or the IBAN fragment) freely and could list another party's accounts.
- **Control:** both routes now resolve `customerContext.scope(X-Customer-Party-Id)`. A customer
  scope lists only its own `partyId` (any other party answers 404 without calling the use case);
  a customer-scoped search passes the scope's party into the repository query
  (`party_id = :partyId AND <IBAN fragment>`), so the page, `hasNextPage` and the keyset cursor are
  all derived from the caller's own rows. A post-filter was rejected: it would have returned a
  cursor naming another party's account and an empty-but-`hasNextPage` page (an IBAN-existence
  oracle). A customer-acting caller without the header answers 404 with no use-case call; staff and
  machine callers (Unscoped) keep the unscoped search.
- **Residual:** none known for these two routes; neither the response body nor its pagination
  can carry another party's account for a customer-scoped caller.
- **Tests:** `AccountSearchCustomerScopeIT` (real Postgres) pages a fragment matching foreign
  accounts seeded before and after the caller's with limit=1; `AccountCustomerScopeTest` covers
  list/search for own, other and missing header, and
  the write routes (close, pockets, savings goal, rename) refusing other-party and missing-header
  calls with no mutating use-case call.

## 2026-12-03 — Czech protected account (chráněný účet, o.s.ř. §304c–§304e)

**Surface.** `/api/v1/protected-account-requests` (create, read, court-notice, proposal,
proposal/approve, proposal/reject, withdrawal, withdrawal/confirm, withdrawal/decline), table `protected_account_requests` (V39), seven new
outbox event types on the existing account channel, and `ProtectedAccountDeadlineSweep`.

**Model.** The bank OPENS a new, dedicated account by contract (§304c(1)) under the single
published catalog offering whose revision declares capability `legal.protected-account` in the CZ
market (ADR-0405 D6, `GET /api/v2/qualifying-offerings`), pinned to that revision and in its
currency, through the ordinary opening use case (sanctions screening, the pre-resolved v2 pin,
idempotency key `protected-account-<request id>`). The fee-free and no-credit rules are enforced on
the product by product-catalog (ADR-0405 D4). No existing
account is ever re-labelled and nobody designates one, so no account already under enforcement
can be shielded. The court's §304d(3) notice records the payer's account and the debtor's
enforced account — the inputs the follow-up funds-routing step needs.

**Why it is money-path.** The opened account is outside general enforcement blocking
(`ProtectedAccountEstablishedEvent.enforcementScope = EXCLUDED_FROM_GENERAL_ENFORCEMENT`). Opening
one without a genuine court notice lets a debtor route money past creditors; refusing or delaying
one breaches the bank's duty to the debtor.

| Threat | Control |
|---|---|
| One insider opens a protected account alone | Three identities: `ROLE_LEGAL_INTAKE`/`ROLE_LEGAL_COUNSEL` records the notice, `ROLE_LEGAL_OFFICER` proposes (`account.protected.propose`), `ROLE_LEGAL_APPROVER` approves or rejects (`account.protected.establish`). The domain refuses any identity holding two of these (403 `FOUR_EYES_SAME_IDENTITY`) and V39's CHECKs refuse it again. Generic `ROLE_OPERATOR`/`ROLE_ADMIN` are excluded in `account_rest_ext.rego` (`operator-account-write` no longer covers `account.protected.*`) and by `@RolesAllowed`. |
| A machine credential acts as legal staff | Every write requires `ServiceAccountIdentity.isHumanStaff`; `account_rest_ext.rego` vetoes `account.protected.*` for machines (`prohibited`; the single exception is customer-edge's read of one party's status, see 2026-12-13), shutting the `matrix-allows` and `operator-read-any` paths too. No `rules.yaml` matrix line grants these actions — a matrix line is a machine grant no policy vetoes. |
| Self-attested or stale court notice | The notice stores `recordedBy` and `sourceMessageId` and is checked through `CourtNoticeVerificationPort`. The legal-process adapter returns VERIFIED only for one unambiguous ISDS receipt with a latest VERIFIED message signature, verified-extraction court reference, and a human legal-intake attestation binding that receipt to this debtor. Missing evidence, a wrong reference/debtor, duplicate message ids, HTTP errors and transport failures all remain UNVERIFIED. Approval stores the opaque evidence digest after a fresh VERIFIED check. Every OPENING resume re-queries immediately before account creation and completion and requires exact digest equality; stale, missing or malformed evidence returns 409 without completing. A transient outage is recoverable by repeating approval/resume after legal-process recovers. |
| State changes between proposal and approval | Approval re-validates under the row lock (`FOR UPDATE` + `@Version`): status, four-eyes, notice verification. Debtor eligibility beyond that is re-checked by the opening use case itself (sanctions screening of the debtor's legal name). |
| Two concurrent openings for one debtor miss each other | Completion reads the debtor's other established protected account under `pg_advisory_xact_lock` in the same transaction as the write; `ProtectedAccountApiIT` drives two parallel approvals and requires exactly one `ProtectedAccountDuplicateDetected`. |
| Account substitution through the global idempotency namespace | The opening key is bound to a fingerprint of (request, debtor, product) — the opening use case refuses a key reused with another fingerprint — and the returned account must belong to the debtor and carry the resolved offering, or nothing is recorded (`ProtectedAccountApiIT` pre-seeds the key with another party's account and requires 422). The returned id is persisted (`opened_account_id`) before completion; completion and resumption use only the stored id, and a CHECK ties `account_id` to it. |
| The wrong or a substituted catalog product is used (ADR-0405 D6) | No config names the product. The opener requires EXACTLY one qualifying offering: zero or several answer 409 and open nothing (`ProtectedAccountOfferingIT`, two-offerings case); an unreachable catalog answers 503. The adapter re-checks every entry (PUBLISHED, market includes CZ, capability matches, valid currency and hashes) and treats any malformed entry as an outage, never a shortened list that could turn two into one. Currency comes from the pinned revision. |
| A catalog change or outage blocks an opening that already happened | `ProtectedAccountOpener` first looks up the account under the request's own idempotency key and returns it only if it belongs to the debtor and the stored fingerprint matches this request and that account's product; a missing or different fingerprint answers 422. The catalog is asked only when no account exists (`ProtectedAccountOfferingIT`, interrupted-opening case). |
| The protected account is opened with a credit facility | The adapter refuses any offering whose revision does not carry `features.overdraft` as an explicit JSON `false` (`QualifyingOfferingAdapterTest`). |
| A caller supplies its own pin to skip the catalog | `OpenAccountCommand.pinnedRevision` is never mapped from a request body; `AccountService` accepts it only without a passport grant and only when `productId` equals the pinned offering, so the account and its pin cannot name different products. |
| A public caller pre-occupies the opening key | Openings use the reserved `protected-account:` key namespace; the public `POST /api/v1/accounts` refuses any Idempotency-Key with that prefix (400). |
| Shielding the wrong source account (§304c(4)) | The debtor-named enforced account must be the debtor's own account at this bank (another party's answers 404); a debtor with several open accounts here must name one (400). Re-designation is modelled since #18098 (section below). |
| Screening a name the requester typed | The debtor is looked up in the party directory and must match the keyed name; screening runs on the directory's legal name. |
| Replaying one court message onto another debtor | The verification port must confirm the message names this debtor; a unique index binds one inbound message to one request (422 on reuse). |
| Unilateral withdrawal to kill a request | Withdrawal needs the debtor's signed document reference, is recorded by one identity and confirmed or declined by another, neither the proposer nor the notice recorder (domain + V39 CHECK); while pending the request cannot progress and is still escalated. |
| Crash between opening the account and recording it | The request stays OPENING; the approver repeating the call resumes — from the stored account if it was recorded, otherwise through the fingerprinted idempotent opening and the same ownership/product verification. The sweep escalates an OPENING request past its date. |
| Dead ends hide a statutory breach | Reject returns the request to READY for a new proposal; withdrawal is possible until OPENING; every unfinished state past its date is escalated once. An UNVERIFIED result caused by a legal-process outage does not become a permanent terminal state: after recovery, the operator repeats approval or OPENING resume and the fresh evidence check decides. |
| Automated funds routing trusts an unsigned projection | No funds-routing consumer exists or is activated in this change. `payerAccount`, `enforcedAccount` and `receivedOn` are audit inputs only and MUST NOT authorize a transfer until a versioned contract binds them to the same signed evidence snapshot used for verification. |
| Deadline silently missed | Statutory `dueBy` = request + 5 CZ working days (§304c(1)), never moved; the sweep selects only requests past their date, isolates each one (per-item failure counted on `openbank.protected_account.escalation.failures`), and records liveness only when every item succeeded. |

**Documented choice — late court notice.** A notice received after `dueBy` does not reset the
statutory deadline (kept as breach evidence, `courtNoticeLate=true`); `operationalDueBy` = next
working day after receipt drives escalation.

**Documented choice — duplicates.** The bank never refuses a second protected account
(§304c(1), §304e(1)); it opens, records `duplicateOfAccountId` with `duplicateDiscoveredAt`, and
sets `courtsNotifyBy = discovery + 7 calendar days`.

**Out of scope — court notifications.** This service does not SEND the statutory notices (that a
protected account was established, and the 7-day duplicate notice of §304c(1)); it records the
obligation (`ProtectedAccountEstablished`, `ProtectedAccountDuplicateDetected` with
`courtsNotifyBy`). legal-process-service consumes both events and drives the four-eyes ISDS notice
to each court (#18099, its threat model §2b).

**Residual / follow-ups.** Moving funds that arrive for the debtor into the protected account by
end of that working day (§304c(3)/(4)) using the notice's payer and enforced accounts; the §304d
crediting rule; fee exemption in billing, and the ADR-0405 usage-fee rule (`same-as-source-account`: transaction fees never worse than the source account's) which is per debtor and NOT enforced anywhere yet; the jurisdiction is fixed to CZ in `ProtectedAccountOpener` because the request carries none; the enforcement-side exclusion in libs-restriction
(#18037); the §304c(4) 14-day re-designation (#18098); the §304e court decision path; deployment of legal-process with the account M2M audience/authorization and operator attestation workflow; a named statutory calendar (#18068); admin-ui.


## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For account-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied account references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-12 — in-tree producer for `openbank.restriction.snapshots` (ADR-0397 D2, #16324)

The topic's publisher is now legal-process-service (KafkaUser `legal-process-service`, Write +
Describe only), relaying four-eyes confirmed LEGAL restriction revisions and RELEASE tombstones
from its transactional outbox, keyed by `restrictionId`, schema v1 exactly as
`AccountRestrictionSnapshotRequest` declares (no reason code). The consumer-first allowlist entry
in `rules.yaml` is removed. Nothing changes in account-service: the payload remains untrusted
input to the same fail-closed consumer, barrier and DLQ.

## 2026-12-11 — ADR-0352 product-IR onOpen shadow

Account openings are re-decided, after the fact, by the `onOpen` hook of the product IR of the revision
the account was pinned to (ADR-0341 pin). Shadow only: `AccountService.openAccount` keeps deciding. (The
`decision-mode: ir` path, built later and off by default, is the 2026-12-12 section below.)

| Threat | Control |
|---|---|
| The shadow blocks, delays or fails an opening (availability) | Nothing runs in the opening transaction. A `suspend` scheduler enqueues committed, pinned `accounts` rows into `account_product_shadow_input` (V43) afterwards; each item's failure is that item's outcome, never the batch's or the opening's. |
| A tampered or substituted IR is trusted (integrity) | The IR is used only after `PinnedRevisionLoader` recomputes its canonical hash and verifies the publish-path signature; the copy must match the ACCOUNT's pin (revision id, number, IR version, IR hash, content hash). A catalog answer for another revision is never stored. Local copies are insert-only, enforced by a trigger. |
| Verification switched off reads as agreement (repudiation of evidence) | `verification.mode=disabled` (default) compares nothing and is counted as `not_comparable{reason="verification_disabled"}`; an empty hook is `NOTHING_COMPARED`; rules gated on attributes the opening state lacks are `rule_unmapped`. None is agreement. |
| Dev signing secret accepted in production (spoofing) | `hmac` verification is refused outside dev/test launch modes: the verifier is not built, the shadow compares nothing, and `openbank_product_shadow_verifier_config_failed_total` rises. A verification misconfiguration deliberately does not fail the boot, so it cannot take openings down. |
| A poison or transient queue row wedges the shadow or inflates evidence | Only an IR evaluation defect is recorded as a verdict; database or network failures are retried and exhausted after 12 attempts. A stale claim counts as an attempt. Metrics are emitted only after the queue row was written, and every finished row is counted once by outcome. |
| Blocking verifier on the event loop (availability) | Only the pure `loader.load` call runs, on `Dispatchers.IO`. |
| Shadow stops silently | Workflow liveness `account-product-shadow` (ADR-0237), registered at boot when enabled. |

No new inbound API, Kafka topic, event schema or credential. One new outbound read on the existing
product-catalog client and M2M identity (`GET /api/v2/revisions/{id}`), from the scheduler only.
Residual: only allowed openings are observable (a refusal writes nothing), and IR v1 admits `REJECT` on
`prePosting` only, so a verified revision cannot yet express an onOpen refusal; the comparator handles it
so a later IR version cannot diverge unobserved. OpenBao `verify` role for account is not provisioned by
this change.

## 2026-12-13 — Protected-account status read and front-line client-document hand-over

**Surface.** `GET /api/v1/accounts/{accountId}/protection`, `GET /api/v1/parties/{partyId}/protection`
(actions `account.protected.status` / `account.protected.partyStatus`) and `POST /api/v1/protected-account-requests/{id}/client-documents`
(action `account.protected.client-document`), table `protected_account_client_documents` (V47, append-only).

| Threat | Mitigation |
|---|---|
| The status read widens who learns that a debtor is in enforcement | Response is five fields (protected, requestId, status, designatedAccountId, designatedAt), and on the party read `withdrawalPending` and `requestInProgress`, bare booleans — no debtor name, no court reference, no actor names. Roles are front-line operator/supervisor, the four legal roles, compliance and auditor; `@RolesAllowed` and `account_rest_ext.rego` carry the identical set. |
| Admin or viewer read it through the generic `*.read` grant | The action is deliberately `account.protected.status`, not `*.read`/`*.list`, so base `operator-read-any` never matches; ADR-0397 D5 keeps admin and viewer out. OPA tests and `ProtectedAccountStatusIT` assert 403 for both. |
| customer-edge reads a party's status (customers see their own protected account) | Its own client only: `service-account-openbank-edge`, identity-pinned with `machine_named` on its own action `account.protected.partyStatus`; the resource also requires the verified client id. Every other `account.protected.*` action stays vetoed for it, and this one for every machine but this and party-service (next row); OPA tests enumerate the grant table, plus IT. Landed with its caller (`CustomerProtectedAccountResource`), which takes the party only from the customer token, and its pact, replayed by `AccountPactFolderProviderVerificationTest` under the edge identity. **Residual:** account-service cannot verify whose session is behind the call and trusts the edge completely. A stolen edge client credential, a compromised edge process, or a bug in the edge's own party binding or merge resolution could each read the protection status (that a person is in enforcement, plus the request id) of any party id they can name. The exposure is this one read: no write, no request detail, no other action. |
| party-service reads a party's status (merge guard, #19284) | Its own client only: `service-account-openbank-party` (`ROLE_API`), a separate identity-pinned rule on the same action, so no shared role is widened. The pact is replayed under that identity by `AccountPactFolderProviderVerificationTest`. party-service binds only `requestInProgress`. **Residual:** a stolen party-service client credential could read the protection status and request id of any party id it can name; it already lists accounts by party. |
| A party merge hides a request in progress | party-service refuses the merge while `requestInProgress` is true, and when the status cannot be read or the field is missing. This service reports the flag even when an established request is the one shown; `ProtectedAccountStatusIT` asserts the party-service client sees a later request behind an established one. The 409 names no protected account: `ROLE_ADMIN` may merge but may not read the status. **Residual:** anyone who may merge can learn that some request is unfinished. The check and the merge are not one transaction, and intake and opening here do not check whether the party is already merged, so a request filed during or after the merge is still stranded; `openbank-infra/scripts/protected-account-stranded-requests.py` lists those. |
| A machine credential reads status or hands over a document | `isHumanStaff` on the account read and the hand-over, and the `prohibited` veto on `account.protected.*`. The party read is the one endpoint that admits machines, and only the verified clients of customer-edge and party-service (rows above); everyone else there must be human staff. IT asserts 403 for a service account holding operator and legal roles. |
| Probing by id enumerates parties | Unknown account / party is 404, same body shape as any unknown resource, with its own code (`PROTECTION_ACCOUNT_NOT_FOUND` / `PROTECTION_PARTY_NOT_FOUND`) so customer-edge can tell an unknown party from a missing route. The account read is staff-only; the party read is staff plus customer-edge, which never relays a party id chosen by the customer, and party-service, which asks only about the party being merged. Every call audited by the authz interceptor. |
| Front-line uses the hand-over to advance a request or launder a court notice | The hand-over writes only the new table: no status, escalation, `operationalDueBy` or version change and no outbox event; it never touches `court_notice_source_message_id`, so it cannot reserve a court message. Every row is `UNVERIFIED` (CHECK). Recording the notice stays `account.protected.notice` (intake/counsel); IT asserts the operator still gets 403 there and that the request row is byte-identical before and after. |
| Hand-over record is rewritten after the fact | Trigger refuses UPDATE and DELETE; actor (`supplied_by`) and time recorded server-side. |
| Malicious or oversized upload | Allow-list `application/pdf`, `image/png`, `image/jpeg`; 5 MiB cap checked on the encoded length before decoding, again after decoding, and by a CHECK (`size_bytes = octet_length(content)`); the media type is the caller's label and is NOT checked against the bytes, so a mislabelled file is stored as given; SHA-256 is a database-generated column, so it cannot disagree with the stored bytes. Content is never served back by this change and never logged — logs carry ids only. |

**Residual.** No malware scanning of stored content (no read-back path exists yet; add scanning before any download route). The monthly protected amount of a §304c account is not modelled in account-service, so the status read does not report it.

**Reading a failure.** Both reads answer 503 when no authorization decision can be reached, and a database failure is a 500. Any non-2xx answer means the status is unknown: a caller must not show it as established, nor as "not protected". `openapi.yaml` states this and admin-ui renders "state unknown". In both reads an ESTABLISHED request wins over any newer one, so a later row cannot hide protection.

## 2026-12-15 — Client-document retention and erasure (follow-up to #18800)

**Surface.** `POST /api/v1/protected-account-requests/{id}/client-documents/{documentId}/erasure`
(action `account.protected.client-document-erase`), `ClientDocumentRetentionSweep`, migration V48.

**Correction to V47.** V47's comment and the section above describe the table as append-only, with
all UPDATE and DELETE refused. From V48, rows are never deleted and the only permitted UPDATE is
controlled erasure: content and `file_name` set to NULL and `reference` set to the fixed value
`ERASED`, together with `erased_at`, `erased_by` and `erasure_reason`, every other column unchanged. A tombstone can never change again.

| Threat | Mitigation |
|---|---|
| Client copies are kept forever | `retain_until` defaults to seven years, aligned with `governance.yaml` (2 557 days for new rows; calendar-year backfill). The daily `suspend` scheduler erases expired content. Liveness and failure/erased counters expose the run. |
| A data-subject or legal erasure cannot be honoured | Human compliance/legal counsel only (`@RolesAllowed`, OPA and machine veto). Reasons are `DATA_SUBJECT_REQUEST` or `LEGAL_ORDER`; `RETENTION_EXPIRED` is sweep-only and the trigger rejects it before expiry even via direct SQL. |
| A tombstone still names a person | `reference` and `file_name` are typed by staff or taken from the client's file and may carry a name or an identifier. Erasure clears both; the trigger and the `chk_pa_client_doc_erased_empty` CHECK refuse a tombstone that keeps either. `ClientDocumentErased` carries ids, actor, time and reason only, and the hand-over emits no event (`ClientDocumentRetentionIT`). |
| Documents whose erasure keeps failing starve the rest | Each run pages the whole expired list by keyset (`retain_until`, `id`), so a failing row is passed and retried on the next run. Failures are counted and withhold the liveness success. |
| Erasure destroys accountability | The row remains as a tombstone; erasure actor/time/reason are stored and a `ClientDocumentErased` audit event is written to `account_outbox` in the same transaction. A failed audit write rolls back the erasure so the request or sweep can retry; an already-erased replay writes no second event. `ClientDocumentRetentionIT` covers the real HTTP/PostgreSQL rollback, retry and winning-actor cases. DELETE remains forbidden. |
| The old fixed-window status read loses an established request | The query returns all party requests, newest first, before priority selection; an IT covers 50 newer pending requests. |
| The eraser cannot find what to erase, or the list itself discloses more than needed | `GET .../client-documents` (action `account.protected.client-document-inventory`) lists id, kind, hand-over time and erasure time only, `no-store`. Reference, file name and content are not even selected. Same two roles as the erasure; operator, admin and every machine are denied (OPA tests, `ClientDocumentInventoryIT`). Unknown request is 404. |

**Residual.** Erasure cannot remove bytes from existing backups; their lifecycle remains governed by
the platform backup/retention controls. The generated content hash is removed with the bytes, so a
tombstone cannot prove the exact original content. Rollback restores V47's trigger and drops V48's
columns; erased content, file names and references cannot be restored. The hand-over response
is kept in Redis for idempotent replay for up to 24 hours. It omits `reference` and
`fileName`, so no copy of them is there to outlive an erasure: `ClientDocumentRetentionIT` scans every Redis
value after the hand-over, after the erasure and in the replayed response. The record keeps a SHA-256
fingerprint of the whole request until its TTL ends.

**Residual: `PARTY_ERASED` does not reach these documents (#19280).** `PartyEventConsumer` handles that
event without considering `protected_account_client_documents`, so after a party is erased its handed-over
documents stay until a person erases them or their retention ends. Nothing is deleted automatically on
purpose: whether and when they must go depends on the open question below.

**Open question for counsel and the DPO (undecided).** On what legal basis, and for how long, may the bank keep
copies handed over as `IDENTITY_DOCUMENT`? The seven-year default is the service-wide retention in
`governance.yaml`, applied to every document kind; it is not a finding that the basis covers copies
of identity documents. Until they answer, no basis is claimed here, and a per-kind retention
period, or refusing that kind at hand-over, may follow from the answer.

## 2026-12-13 — Protected account: front-line staff file and read, legal decides

**Change.** `ROLE_OPERATOR` and `ROLE_SUPERVISOR` gain explicit `account_rest_ext.rego` grants
(and matching `@RolesAllowed`) for `account.protected.read`, `account.protected.request` and
`account.protected.withdraw`: reading a request, filing one for the client, and recording the
client's withdrawal. A §304c protected account is something the debtor asks for; the client
already holds the enforcement documents, so the staff serving that client are not a tipping-off
audience. Recording the court notice (`account.protected.notice`) is NOT granted: it is the
evidence that makes the duty arise, moves the request to READY and clears the escalation, so it
stays with `ROLE_LEGAL_INTAKE`/`ROLE_LEGAL_COUNSEL`; a filing with an embedded `courtNotice` from
front-line staff is refused (403). A separate client-document hand-over action is a follow-up.

| STRIDE | Threat | Mitigation |
|---|---|---|
| E | Front-line staff open a protected account alone | Decisions are unchanged and legal-only: `account.protected.propose` (`ROLE_LEGAL_OFFICER`), `account.protected.establish` and `account.protected.withdrawDecide` (`ROLE_LEGAL_APPROVER`). |
| S/E | Front-line staff inject unverified evidence | `account.protected.notice` stays legal-only in rego, `@RolesAllowed` and `requireNoticeRecorder` (also for a notice embedded in the filing). Rego tests and `ProtectedAccountFrontlineIT` require 403 for operator/supervisor on court-notice, propose, approve, reject, confirm and decline. |
| E | Grant leaks via a generic path | Grants are explicit, not via `operator-read-any` (`account.protected.read` is withheld from it by `rules.yaml: authz.operator_read_any_excluded_actions`, added by #18767; the rego tests read the real generated data, so they pass only with that exclusion in place and measure the explicit grant). `ROLE_ADMIN` and `ROLE_VIEWER` stay denied (ADR-0397 D5); the machine veto on `account.protected.*` is unchanged for every action in this section (its one exception is `account.protected.partyStatus` for customer-edge), so a service-account holding `ROLE_OPERATOR` is still refused. |
| I | Front-line reads requests of clients it does not serve | **Decision:** no relationship/branch scoping, the same model as `account.read`, which operators already hold fleet-wide via `operator-read-any`; no party/branch binding exists to bind to, and no reduced projection is introduced. The full request DTO was reviewed: it carries the debtor's request, the court notice fields and the legal workflow's staff identities, and no link to a criminal seizure, AML case or restricted legal case (those live in the account-restriction projection, not here). **Residual:** every successful read writes an access log line (`protected-account read: request=<id> actor=<username>`, no client data); that is an operational log, not a tamper-evident audit record, and the authz interceptor records allow decisions only as a metric. |
| R | Who filed for the client | The filer and withdrawal recorder are the front-line staff member's own username, as for legal intake. Filing persists the filer as `protected_account_requests.requested_by` (V45) and in the additive nullable `requestedBy` field of `ProtectedAccountRequested` v1; the idempotency record is not the audit record. Pre-V45 rows/events retain NULL because their filer cannot be reconstructed. |
## 2026-12-12 — ADR-0352 product-IR onOpen `decision-mode: ir` (built, not enabled)

`openbank.account.product-ir.decision-mode` now accepts `ir` (default stays `shadow`; no environment sets
`ir` in this change). In `ir`, `AccountService.openAccount` asks `IrOpeningDecider` for the verified
`onOpen` verdict of the revision just pinned, BEFORE anything is written: before the passport intent is
prepared, before the passport opening is staged, and before the account row. The decision uses the pin
instant (`pinnedAt`), the instant the revision was resolved at. A passport opening commits its `openedAt`
later (on admission), but its revision and the decision are both fixed at submission. A pinless opening
in `ir` is refused as 422 `PRODUCT_IR_UNDECIDABLE` (reason `NO_IR` in the log and `refused_total{reason}`), never decided on legacy. The shadow keeps running alongside.

| Threat | Control |
|---|---|
| An unsigned or substituted IR decides an opening (tampering, spoofing) | Same trust path as the shadow: `PinnedRevisionLoader` verifies the publish-path signature, and the copy must equal the account's pin. Any failure refuses the opening (`PRODUCT_IR_VERIFICATION_FAILED`, `PRODUCT_IR_PIN_MISMATCH`); an unverified copy is never stored. The `ir` verifier is built strictly: a misconfiguration fails instead of degrading to "compare nothing". |
| `ir` enabled without verification, or with a broken verifier (spoofing, availability) | `ProductIrModeGuard` (`@Startup`) refuses the boot for `ir` with `verification.mode=disabled`, an unknown mode, or `hmac` outside dev/test, mirroring billing. In `ir` it also builds the verifier at boot, so a missing secret, an unreadable CA file or a bad OpenBao setting fails the boot instead of every account use case on first request. |
| The IR cannot decide and the legacy path silently decides instead (integrity) | No fallback. No IR on the pin, an unsupported fact (an attribute or posting predicate, another currency), an evaluation fault, an unavailable catalog or verifier each refuse with their own `IrOpeningRefusal` (logged, counted by reason): 503 `PRODUCT_IR_UNAVAILABLE` + `Retry-After` when transient, otherwise 422 `PRODUCT_IR_UNDECIDABLE`, rendered by libs-runtime's `DomainExceptionMapper` (no service-local mapper). Nothing is written. |
| A skipped decision reads as success (repudiation of evidence) | Verdicts are distinct enum values: `ALLOWED`, `NO_ONOPEN_RULES`, `REJECTED`, `REFUSED`. `openbank_product_ir_opening_decision_total{outcome}` and `openbank_product_ir_opening_refused_total{reason}` are registered at 0 on boot in every mode. |
| An IR reject is overridden (integrity) | A rejecting rule raises `ProductIrOpeningRejectedException`, 422 `PRODUCT_IR_REJECTED`; the body names no rule or customer detail. |

No new inbound API, topic, schema or credential; in `ir` the existing product-catalog revision read moves
onto the opening path (bounded by the same client and circuit breaker). Residual: in `ir` a catalog or
OpenBao outage blocks openings (fail-closed, 503); IR v1 admits `REJECT` on `prePosting` only, so a
verified revision cannot yet reject an opening; a recovered passport opening is not re-decided (it was
decided when first submitted); a passport opening committed on a later day than its pin is decided on
the pin date, which is the date its revision was chosen. ADR-0352 §9 permits `ir` in an environment only after the shadow shows zero
divergence there; the flip is a separate gitops change.

## 2026-12-12 — Protected account §304c(4) re-designation and the staff work list (#18098)

**Surface.** `POST /api/v1/protected-account-requests/{id}/redesignation`, `.../redesignation/designation`,
`.../redesignation/confirm`, `.../redesignation/reject`, and `GET /api/v1/protected-account-requests`
(paged work list); V44 adds nullable `redesignation_*` columns with CHECKs; five new outbox event
types; the existing `ProtectedAccountDeadlineSweep` also escalates overdue re-designations.

**Why it is money-path.** `ProtectedAccountEnforcedAccountRedesignated` is the signal a future
funds-routing consumer switches the SOURCE account on. Switching it to an account the debtor does
not own, or without the debtor's signed designation, would route a third party's income or let a
debtor move protection away from the account under enforcement.

| Threat | Control |
|---|---|
| One insider switches the source account alone | Three roles: `ROLE_LEGAL_OFFICER` issues the call (`account.protected.redesignationRequest`), `ROLE_LEGAL_INTAKE`/`ROLE_LEGAL_OFFICER` record the debtor's signed designation (`account.protected.redesignate`), `ROLE_LEGAL_APPROVER` confirms or rejects (`account.protected.redesignationDecide`). The domain refuses a confirmer who recorded the designation or issued the call (403 `FOUR_EYES_SAME_IDENTITY`) and V44's `chk_protected_account_redesignation_confirmer` refuses it again. `ProtectedAccountRedesignationIT` drives maker == checker and caller == checker to 403. |
| Machine or generic operator acts | Every endpoint of this section requires `ServiceAccountIdentity.isHumanStaff`; `account_rest_ext.rego`'s `prohibited` vetoes `account.protected.*` for machines, except customer-edge's `account.protected.partyStatus` read. Front-line staff (`ROLE_OPERATOR`/`ROLE_SUPERVISOR`) may read details, file a request and record a client's withdrawal; the queue remains legal/compliance/auditor-only and every re-designation action remains legal-only. `ROLE_VIEWER` and `ROLE_ADMIN` receive no front-line grant (rego tests + IT). |
| Designating a third party's account | The service loads the account and requires `partyId` == debtor; foreign and unknown ids both answer 404 (no enumeration). At confirm, the repository locks the request row and then the designated account row, revalidating ownership and open status in the same transaction; a concurrently closed account answers 422 without a state change or outbox event. `ProtectedAccountRedesignationIT` drives that close/confirm race through real HTTP and JDBC locks. The protected account itself and the current source are refused (400; V44 CHECK `..._not_self`). |
| Self-attested designation | The designation carries the reference of the debtor's signed document (required, ≤128) and the recorder identity; the confirmer is a different identity who checks it. Document verification against a signed-evidence store is NOT automated (residual, as for withdrawal). |
| Deadline miscounted or silently guessed | The deadline is computed by the shared `LegalDeadlineEvaluator` (ADR-0395 D3) and frozen at the call with its provenance (`deadlineBasis`). The CZ pack has no §304c(4) requirement yet, so the rule is configuration (`calendar-days-after`, 14, verification `unverified`) — visible in every response and event. An unsupported or invalid configured rule stops the service at boot (`@Startup` probe), never yields a guessed date. |
| Overdue call never noticed | The sweep selects only open, unescalated cycles past `dueBy`, escalates each once in its own transaction, counts failures on `openbank.protected_account.escalation.failures{kind}` and records liveness only when both lists loaded and every item succeeded. The IT drives the REAL cron past a poisoned row. |
| Work list leaks who is under enforcement | `GET` is restricted to human legal, compliance and auditor staff. Its action is `account.protected.queue`, deliberately not `*.list`/`*.read`, because `rest.rego`'s `operator-read-any` grants every such action to `ROLE_OPERATOR`/`ROLE_ADMIN` (measured with `opa eval`: a hypothetical action named with a `.list` suffix resolved `allow=true, reason=operator-read-any` for an operator). Front-line detail-read access does not open the queue: `ProtectedAccountFrontlineIT` requires 403 for operator and supervisor. Each item is a strict subset of the detail (no debtor name, notice contents or staff identities), as checked by `ProtectedAccountRedesignationOpenApiTest`. |
| Decision applied to replacement evidence | Both decision endpoints require the request version from the detail the approver reviewed. The service verifies it before account revalidation and under the request row lock. If the designation was replaced, the decision returns 409 before a write or outbox event. |
| History overwritten | Only the current cycle is on the row; a new call after COMPLETED replaces it. Every cycle's call, designation, rejection, switch and escalation is an outbox event committed with the row change. |

**Residual / follow-ups.** (1) A verified CZ-pack requirement for §304c(4) (trigger, calendar vs
working days, period-end shift) should replace the configured rule. (2) What the bank does when
the debtor never designates (the escalation is the only consequence today).

The detail action `account.protected.read` is excluded from the shared `operator-read-any` rule
by `rules.yaml`. `ROLE_OPERATOR` receives it only through the explicit front-line grant; `ROLE_ADMIN`
remains denied. The Account OPA tests verify both sides against the real generated governance data.

## 2026-12-16 — Account Product IR shadow verification (ADR-0352)

The Account shadow scheduler now authenticates to OpenBao as the Kubernetes ServiceAccount
`accounts/account-service`. The `account-ir-verify` role binds that exact namespace and identity
and issues tokens with a ten-minute maximum lifetime. Account's openings continue to be decided
in `shadow` mode.

| Threat | Control |
|---|---|
| A co-tenant pod impersonates Account or takes over publication (spoofing, elevation of privilege) | OpenBao checks the workload's Kubernetes token against the named role. The attached `product-ir-verify` policy permits verification on the Product IR Transit keys. Signing and key administration require separate authority. |
| A substituted verifier endpoint accepts a forged revision (tampering) | The client requires TLS and trusts the `openbank-ca` root from the existing read-only Account TLS mount. The Transit verification input is the revision signing identity and its signature. The loader binds the verified result to the account's frozen catalog pin. |
| A role, certificate or Transit failure masks a lack of shadow evidence (availability, integrity) | Failed verification prevents that revision from contributing a comparison. Check successful comparison, divergence and non-comparable counters together before treating a window as evidence. Verify the role before promoting the shadow rollout. |

Residual risk: compromise of the Account pod exposes its short-lived verify authority. Only
committed openings reach the shadow scheduler, so the resulting observations cover those openings.
Roll back by returning the shadow verifier to `disabled`.

## 2026-12-17 — Retire the redundant NGINX public API ingress path

The public API host is now served only through the shared Envoy Gateway HTTPRoute; this service's NGINX Ingress and its `ingress-nginx` namespace peer in the `account-service`-ingress-allow-list NetworkPolicy are removed. This narrows the trust boundary: one fewer namespace can reach the service port, and the Gateway path keeps the same TLS, authentication and OPA authorization controls, which are enforced in the service and not at the edge. No new inbound or outbound call, credential, role, topic or API listener is introduced.

Residual risk: the per-client connection cap that NGINX applied (`limit-connections`) has no Envoy Gateway equivalent, so only the per-client request rate limit remains at the edge. Rollback is a revert of the change, which restores the Ingress and the policy peer; it does not by itself restore DNS.

## 2026-12-18 — Admin JIT elevation verified against legal-process (ADR-0406 slice 2)

An ADMIN may act on protected-account requests only while legal-process holds a live elevation for
the admin's verified token `sub`. Sandbox only: the switch is off
by default and the service refuses to start with it on unless the deployment label is exactly
`sandbox` (`AdminElevationSettings`, `@Startup`); the `admin-elevation-prod-disabled` gate makes any
change to either setting visible in review. Residual risk: it does not stop someone who deliberately
labels a production deployment `sandbox`.

| Threat | Control | Evidence |
| --- | --- | --- |
| A browser forges an elevation (header, claim or id) | `AdminElevationAugmentor` reads nothing from the request: it asks legal-process `GET /api/v1/internal/admin-elevations/live` over this service's own `m2m` identity, which legal-process pins by name in code and in OPA (`machine_named`), and keeps the record only if its subject equals the token `sub`. | `AdminElevationGuardTest`, `AdminElevationVerificationHttpTest`, legal-process OPA tests |
| A READ elevation writes because OPA is advisory | Startup refuses an enabled elevation unless the authorization interceptor enforces decisions. | `AdminElevationBootTest`, `AdminElevationSettingsTest`, `rest_test.rego` |
| An expired, ended or another admin's elevation is used | The augmentor drops an expired record; OPA vetoes an expired, READ-violating or machine-held elevation; every request is re-admitted by legal-process (`POST .../uses`), which re-checks live state and subject under a row lock and refuses (403) otherwise. | `AdminElevationGuardTest`, `account_rest_ext_test.rego` |
| legal-process is down and the admin is served anyway, or served unaudited | Unreachable at verification: no elevation (an ADMIN holds no legal role, so 403). Unreachable at admission: 503 before the handler. | `AdminElevationGuardTest`, `LegalProcessElevationVerifierTest` |
| An elevated request refused by `@RolesAllowed` (proposing without the officer role) leaves no trace, since that check precedes the admission filter | `AdminElevationRefusalAudit` records it at legal-process from the authorization-failure event. Best effort: nothing was served, so if legal-process is down the attempt is only in this service's log. | `AdminElevationHttpIT` |
| legal-process is slow or down and takes ordinary admin work with it | **Accepted cost.** With the flag on, each ADMIN request makes one call to legal-process and an elevated one two, with short timeouts. Without an answer an ADMIN keeps their ordinary access; only a request already verified as elevated gets 503. Non-admin and machine callers never make the call. | `AdminElevationGuardTest` |
| A READ elevation is used to write, or takes away the admin's ordinary reads | OPA refuses every write under READ. An action named `.read`, `.list` or `.search` that the same person may perform without the elevated role stays allowed; other unlisted actions are refused, even if they only read; legal and protected actions never take that exception. | `account_rest_ext_test.rego`, `rest_test.rego` |
| An elevation is used to erase a client document, which cannot be undone and needs one person only | Refused twice, independently: `admin_elevation.excluded_actions` in the shared policy and the rule in `account_rest_ext.rego`. Compliance and counsel keep the action in their own role. Status and the content-free document list are READ; handing a document over is WRITE. | `account_rest_ext_test.rego` (`test_client_document_erase_is_on_the_exclusion_list`, `test_client_document_erase_denied_by_the_account_rule_alone`, `test_client_document_elevation_decisions`) |
| An elevated admin both makes and checks | Unchanged: maker ≠ checker compares the acting principal, which is the same person under any number of roles. | existing protected-account tests |

## 2026-12-18 — Product-IR signatures: accept the dual-format key and enforce the ML-DSA-87 half (ADR-0403 D5, #18533)

The product-IR verifier now accepts a configured LIST of classical key ids (`openbank.account.product-shadow.verification.accepted-key-ids`, default: the single `key-id` as before) and enforces the ML-DSA-87 half of a dual-signed revision through the shared `ConsumerIrSignatureVerifier` (openbank-libs-runtime, reusing product-catalog's `DualIrSignatureVerifier`). The half is stored with the immutable local copy (V46, two nullable columns covered by the existing immutability trigger, pair-or-neither CHECK). No new endpoint, caller, credential or event; the OpenBao role keeps `verify` only (`product-ir-verify` already grants `transit/verify/product-ir-publish-v2`), and the ML-DSA half is verified locally against public keys from configuration (`ml-dsa-trusted-keys`), never fetched from OpenBao or taken from the signature. **Spoofing/Tampering:** a signature under any key id outside the accepted list is invalid; a present ML-DSA half that does not verify under a trusted key is invalid even when the classical half verifies; a half-present pair from the catalog is refused before it is stored. **Downgrade:** a revision signed under a key listed in `dual-required-key-ids` (the fresh v2 key) and missing its ML-DSA half is invalid; a configuration that lists a dual-required key but no trusted ML-DSA key fails verifier construction rather than silently dropping the requirement. Legacy-key revisions stay valid classical-only. Evidence: `IrDualSignatureConsumerTest` (legacy-only, dual valid, tampered half, missing half, unknown key, half-present pair, misconfiguration) and `ConsumerIrSignatureVerifierTest`. **Residual:** until gitops sets the three keys (owner step: it needs the ML-DSA public key read from OpenBao), the service accepts only the legacy key, so product-catalog must not flip to `dual` before every consumer is configured. Rollback: revert the application first; the V46 columns are additive and ignored by earlier binaries.

## 2026-12-18 — OpenBao listener certificate reload and TLS on 8200 (#18710 phase 2)

Closes the residual recorded for this service's OpenBao leg: OpenBao re-read its listener certificate only on
restart or SIGHUP, and nothing sent one, so a renewed Secret never reached the running listener. A `tls-reloader`
sidecar in the OpenBao pod now sends SIGHUP when the mounted certificate changes, and a blackbox probe measures
the certificate the listener actually serves on 8200 and 8203, with alerts before expiry, when it falls behind the
Secret, and when the measurement is missing (**D/S**: an expired listener certificate is a total outage of the leg
and would tempt an operator to skip verification). Both listeners now require TLS 1.3 and prefer the hybrid
X25519MLKEM768 group; the former plaintext 8200 listener is TLS as well (**I/T**). No new caller, route, role or
authority; this service's client, CA and port are unchanged. **Residual:** a reloader that stops working is caught
by the served-certificate alerts, not prevented; the operator reload is in runbook 0027. Rollback: revert and
restart the OpenBao pod.

## 2026-12-22 — Savings-proposal list decides customer scope from the token (#17843)

`GET .../savings-goal/delegation/proposals` treated a missing `X-Customer-Party-Id` as the
operator inbox and returned every proposal on the account. Customer-edge holds `ROLE_OPERATOR`
and is granted `account.read`, so a customer-acting token that omitted the header could read
another party's withdrawal proposals, amounts included. The list now resolves `CustomerContext`:
customer-edge without the header is refused, a customer-scoped call sees only proposals that
party owns, proposed, or may approve, and staff without the header keep the operator inbox.
Propose, decide and cancel already required the header. No new endpoint, role, or network edge.

## 2026-12-18 — Product-IR dual signatures: boot refusal and stored cutover (ADR-0403 D5, #18533)

**Downgrade by configuration.** An accepted key id, `key-id` included, that is neither listed in `dual-required-key-ids` (missing, blank or misspelled) nor declared classical-only in `legacy-key-ids` (default `product-ir-publish`) would let a revision signed under it and stripped of its ML-DSA-87 half verify as classical, with no signal. `IrVerificationKeys` is now a `@Startup` bean that builds the verifier's key set at boot, in every verification and decision mode, and the shared `ConsumerIrSignatureVerifier` refuses such a key, a key that is both, and trusted ML-DSA keys without any dual-required key. **Downgrade after cutover.** Before a revision without a half is verified, the lowest revision number of that product stored with a half (`firstDualRevisionNumber`, column added in V46) is read from the database and seeds the cutover, so a restart or another pod's first dual revision is not forgotten. It is sound because only the exact copy that verified is stored (the loader verifies the copy about to be written, also when the revision is already cached from another answer) and product-catalog numbers an offering's revisions in signing order (one open draft per offering, next number allocated under lock, only a draft is signed). **Residual:** (1) a database that holds no dual revision of a product cannot refuse a later legacy-key revision of it, so a forger holding the legacy key keeps that window until the first dual revision is loaded; removing the legacy key from `accepted-key-ids` closes it once no account is pinned to a legacy revision; (2) the check refuses only numbers GREATER than the first dual one, so that forger can also present a revision under a number at or below it; (3) a revision already verified in a running pod stays cached until restart; (4) the signed identity carries the IR's product code, not the offering, and product-catalog does not enforce one offering per IR product code, so two offerings sharing a code could have a genuine legacy revision refused. That fails closed, never open. (5) returning product-catalog from dual to classical makes every later revision of an already-dual product refused here (availability, documented in the operations page). Evidence: `IrDualSignatureConsumerTest`, `ProductShadowServiceTest`, `RevisionIrCopyMlDsaIT`.

## 2026-12-24 — psd2-service reads accounts for AIS (#15016)

A new named reader, `service-account-openbank-psd2` (`ROLE_API` only), gets `account.read`: account by IBAN, account by id and its balance. It gets no list, search or write, and `account_rest_ext_test.rego` checks that every other action is denied to it. The network allow-list admits the `psd2` namespace. **Information disclosure:** this service does not see the PSU's consent, so it cannot limit psd2 to consented accounts; psd2-service does that before it asks (see its threat model). The residual is that a compromised psd2-service could read any account whose id or IBAN it knows, but could neither enumerate the book nor change anything.

## 2026-12-24 — swift-service reads account standing (#15724)

One new caller of `GET /api/v1/accounts/{accountId}`: `service-account-openbank-swift`, over the
existing mTLS listener. The policy grants it `account.read` only (**E**); every other account action
stays denied and is tested. The response is the one existing machine readers get (**I**). No new
endpoint, role, secret or ingress rule: the `payments` namespace was already admitted.

## 2026-12-24 — Customer text for a frozen account

The notification request for a frozen account carries the account number only. The customer learns that
the account is frozen and whom to contact, in one text for every freeze that notifies. The reason stays on
`AccountStatusChanged` for staff and audit. No new endpoint, role, data store or network edge. Evidence:
`KafkaNotificationRequestPublisherTest`, `AccountServiceLifecycleTest`.

## 2026-12-26 — Count of the standing that account reads return (#15724)

Each answered read of one account is counted by account status and by the returned `mayDebit` and
`mayCredit`. **I:** the labels are closed sets with no identifier and no reason, so a series says no more
than the answers themselves; standing that could not be established is counted as `unavailable`, never as
`false`. The counts are operational data for internal dashboards. **D:** a metric that fails is logged and
the read is still answered; the number of series is fixed. No new endpoint, caller, role, data store or
network edge, and no change to an answer. Evidence: `AccountStandingAnswerCountTest`.

## 2026-12-27 — Payment limit reservations (ADR-0374 D5, #15724)

The SEPA Instant deployment supplies ACCOUNT_SERVICE_URL for the new reservation calls.
When payment limits are enabled, only the winning dispatch claimant sends the stored account,
payment ID, currency and amount using the SEPA Instant machine identity. On a timeout or
incomplete reservation response the rail stops before dispatch. If settlement is uncertain,
reconcile the reservation against scheme records before releasing capacity.

Three new write operations let a payment rail reserve, confirm and release a payment's part of the
account's payment limits. **E:** the policy admits three machine identities (domestic, SEPA, SEPA
instant), and a veto closes the operator and matrix paths, so neither staff nor another machine can
release a reservation and give an account a second daily limit. The resource also checks the token
subject, authorized party and service-account username even in advisory mode. It binds the reservation
to that verified rail, so a client cannot impersonate another rail with a display name. **T:** the sum and the insert happen under
a write lock on the account row, so parallel payments cannot share headroom; the payment id is the
primary key, and a reuse with other content is refused. **I:** a refusal names the limit, never an
amount. **D:** a currency without limits, or a failed call, gives no reservation; the rail must then not
submit. **R:** each row records which rail reserved the amount, and when it was reserved and settled. Only that rail
can settle it. Residual risks: a rail that never settles leaves the amount used until the day ends, which
costs the customer headroom. The amount counts on the day it was reserved, so a payment reserved before
midnight and sent after it does not use the next day's limit; rails therefore reserve right before they
submit. A release that overtakes its own reservation answers 404 and the amount stays used for that day.
Lowering the limits per customer and the alert on open reservations are separate changes. Evidence:
`PaymentLimitReservationIT`, `PaymentLimitPolicyTest`, `account_rest_ext_test.rego`.

**Stored data and retention.** One row per payment: payment id, account id, amount, currency, rail
identity, state, reservation and settlement time. The account id makes it personal data. It enforces the
daily limit, keeps a payment id from reserving twice and records which rail reserved and when it was
settled. It is kept for 7 years (`retentionPolicy` in the service's `governance.yaml`, the same as the
three rails). The start date of that period for this table is not defined and no job deletes rows yet;
both are to be settled before any rail is switched on. `PARTY_ERASED` leaves the rows unchanged; the
account they refer to is kept with its name and free-text fields cleared. Database backups keep the rows
for the backup retention (30 days).

## 2026-12-31 — Protected-account steps compare the token subject (#18908)

**S/E:** the protected-account rules that need different people (notice recorder, proposer, approver;
withdrawal requester and confirmer; re-designation caller, recorder and confirmer) compare the verified
token `sub` as well as the username. Either match means the same person, so a username change does not make
one person two, and the next holder of a former username is refused too. Resuming an interrupted opening
grants, so there only the `sub` counts. A token without a `sub` changes nothing (403).
**T:** V50 stores the `sub` next to each username; its CHECKs refuse equal subjects on both sides, and a
trigger clears a `sub` when only the username beside it changed (an older replica during the rollout).
**R:** a step recorded before V50 has no `sub` and is not backfilled. A decision that rests on it is refused;
rejecting, declining or recording the same facts again leads on. Recording the same
facts again may name a second person; the first one is kept and stays excluded by username (domain and CHECK). An interrupted
opening whose approver has no `sub` is rejected back to READY, proposed and approved afresh; an account
it already opened stays with the request, which then cannot be withdrawn. During a rolling update, and after a rollback, a replica on the earlier version still compares
usernames only. **I:** the `sub` is in no API response,
event or log. Refusals keep their codes; no new endpoint, role or network edge.
**Voided steps:** a rejected proposal or designation and a declined withdrawal are cleared, with or without a
`sub`; the system copies nothing into the new step. A colleague may record the same values again and then
answers for them, so the earlier person may review that step. An account opened before a
rejected interrupted opening stays, and still needs a new proposal and approval by two people. The filer
(`requested_by`, V45) is not one of the three identities, as before, unless they file together with the
notice, which makes them its recorder.
**Residual:** two staff accounts of one human have two subjects and count as two people; issuing one account
per person stays an identity-administration control; the verified `person_id` claim is not compared here.
A person excluded by username only, because their step was recorded without a `sub`,
is not recognised after a rename.
Evidence: `ProtectedAccountRequestTest`,
`ProtectedAccountRedesignationTest`, `ProtectedAccountStaffSubjectIT`, `ProtectedAccountRedesignationIT`.

## 2027-01-01 — Protected-account detail names the filer (#18908)

**R:** the request detail returns `requestedBy`, the username stored since V45, next to `enforcedAccountId`,
which it already returned, so an approver can see who filed the request and which account was entered. Both
are information for the approver: no rule compares them. Whoever filed a request may
still approve it, unless they also recorded the court notice or proposed the opening (owner decision,
2026-12-31), to be decided again before anything acts on
`enforcedAccountId`. Today nothing outside this service reads that value, and inside it only the ownership
check and the re-designation rules do. **Missing filer:** a row filed before V45 answers null; the filer
cannot be reconstructed and clients must show it as unknown.
**I:** the field adds a staff username to a response that already names the other staff members of the request,
for the same readers. The work list does not carry it. The token `sub` stays out of every response, event and
log. No new endpoint, role, event field or network edge.
Evidence: `ProtectedAccountStaffSubjectIT`, `ProtectedAccountRedesignationOpenApiTest`.

## Independent staff review for account transitions (#20857)

The operator form sends a staff access token to the fixed `/api/v1/accounts/{id}/lifecycle-proposals`
routes for freeze, unfreeze or close. The assistant can draft the typed fields. It receives no bearer token
or approval-store key. The server requires the native staff role and authorization for the selected
transition on each vote. Both participants need an interactive login, a signed person identifier,
strong authentication and a passkey step-up at most five minutes old.

| Threat | Control |
|---|---|
| Spoofing or elevated privileges | The service reads both identities from the verified staff principal. A different username for the same person cannot sign off. A maker POST can only create a pending request. |
| Tampering and replay | The service compares the stored action, resource, source state, target, revision, reason, nonce, maker and fingerprint. The checker supplies a vote and the reviewed fingerprint. The operator branch refuses generic dispositions and consumes a successful vote once. |
| Repudiation | The proposal ID links the maker, checker and decision. The service uses the checker subject for the native command. Keep only a short case reference in the reason. |
| Disclosure | The native review returns the reason and maker reference to an eligible reviewer. Queue entries identify targets. Treat both as staff data and exclude them from model prompts and application logs. |
| Availability | Pending proposals expire after fifteen minutes. Redis failure blocks disposition. A crash between execution reservation and aggregate commit requires human reconciliation before any new proposal. |

Only administrators may propose or decide closure. The service reads restriction standing before
release or closure and checks again during approval. Unknown or stale coverage and active standing
restrictions prevent dispatch. The release path requires an operator freeze. The native use case
checks the reviewed aggregate version, and closure also applies its balance guard. A restriction
event or credit arriving after the projection or balance read remains a cross-service race.
A live event can require manual reconciliation even after a successful receipt.

Evidence: `AccountLifecycleProposalContractTest` and `AccountServiceTest`.
