<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-balance-service

STRIDE/DFD threat model for the balance bounded context, per ADR-0030 D2.
Money-path service. Reviewed in PR; referenced from ADR-0039.

- **Status:** Draft (lightweight, ADR-0039-aware)
- **Last reviewed:** 2026-07-25 (ADR-0178 Phase 3 — reconciliation publishes the future-value-dated
  pipeline; read-only reporting, no write path and no change to the drift arithmetic)
- **Owner:** balance CODEOWNERS
- **Related ADRs:** ADR-0002 (hexagonal), ADR-0017 (Vault), ADR-0018 (OPA authz),
  ADR-0024/0025 (single IBAN + currency pockets), ADR-0034 (OPA unified authz),
  ADR-0039 (balance as projection of ledger), ADR-0160 (sustained-drift alerting),
  ADR-0178 (value-date-correct reconciliation)

## 1. Scope & assets

Under ADR-0039 the ledger is the golden source and **balance is a projection** — the fast,
queryable view of available/booked funds per currency pocket, plus overdraft (N2) headroom.
It is on the money path because **authorization-to-spend decisions** (`BalanceCoverPort`) are made
here: an over-stated balance permits an unfunded debit; an under-stated one wrongly declines a payment.
Per-account, per-currency operations: credit, debit, holds (place/release), initialize.

Assets protected, in priority order:

1. **Balance correctness per currency pocket** — booked + available, the basis of spend authorization.
2. **Overdraft limits (N2)** — per-pocket headroom that bounds permitted negative balance.
3. **Hold records** — placed/released funds reservations.
4. **Reconciliation truth (Phase A)** — per-currency tie-out of balance projection ⇄ ledger
   deposit-control accounts; the control that detects projection drift.
5. **Idempotency of applied movements** — exactly-once application of booked changes.

## 2. Data-flow diagram (textual)

```
                ┌─────────────────── trust boundary: balance-service ───────────────────┐
 [Payment svc]  │                                                                        │
  BalanceCover  │── 1 ─▶ REST / port (BalanceResource, BalanceCoverPort)                 │
  JWT           │            │                                                           │
                │            ▼                                                           │
 [Reader / UI]  │── 2 ─▶ BalanceService (use case) ── overdraft check ──▶ [Postgres] ─3─ │
  JWT           │            │                                  balances, balance_holds   │
                │            ▼                                  reconciliation             │
 [Scheduler] ─4─┼─▶ BalanceReconciliationService ──▶ Ledger REST client ──▶ [ledger-svc] │
                │      (per-currency tie-out)        balance_outbox ──▶ [Kafka]          5│
                └────────────────────────────────────────────────────────────────────────┘
```

Trust boundaries: (1) caller → REST/port (OIDC + OPA; no mesh mTLS, #1914); (3) service → Postgres;
(4/5) service → Kafka / ledger-service REST.
Domain layer has zero framework imports (ADR-0002); overdraft + reconciliation math are unit-testable.

## 3. Authn / Authz

- Service-to-service callers present OIDC bearer tokens; OPA policy gates credit / debit / hold (ADR-0034). The configured REST hops use HTTP, without mesh mTLS (#1914).
- Money-moving endpoints are role-gated: `@RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)`
  on credit/debit/hold/initialize, supervisor/admin on overdraft-limit override; **no endpoint is
  `@PermitAll`** (locked by `BalanceSecurityContractTest`). On top of role gating, every endpoint now
  carries `@Authorize` (OPA, ADR-0034 Phase 5, issue #266) and `AUTHZ_ENFORCE=true` is set in gitops —
  a denied decision now 403s instead of only logging (advisory). **Residual risk:** every verified
  in-repo M2M caller (settlement-service, transaction-service, account-service, statement-service,
  billing-service, agent-service) authenticates as the same `openbank-services` client, so OPA's
  `input.principal` cannot distinguish "settlement-service asking for credit" from "any other
  caller sharing that client asking for credit" — the identity-scoped `service-balance-m2m` rule
  (matched on `input.principal.id == "service-account-openbank-services"`) is scoped to the
  action-class the verified callers collectively need (no blanket allow across every balance
  action), but not to the specific caller. Tightening this needs per-caller identity (mTLS SPIFFE, ADR-0017, or a dedicated
  OIDC client per caller) — tracked as a follow-up, not solved here.
- Four-eyes approval-decide endpoint: same role set as the gated actions (`OPERATOR`/`ADMIN`),
  plus a domain-level segregation-of-duties check (checker id != maker id) — see §4a.

### Sandbox synthetic payment reservations (ADR-0355)

The dedicated synthetic hold route requires an authenticated Transaction service account with
`ROLE_API`, the Balance hold OPA decision, and an exact match to one of the configured CZK
fixture accounts. Placement is disabled by default. Configuration permits one outbound account
and at most one distinct return account. The sandbox rollout must bind both accounts to the
same verified synthetic party before enabling placement.

Balance stores the synthetic origin on the hold and rejects a conflicting origin or amount
for an existing transaction reference. A release uses the stored origin and requires the same
verified Transaction identity and account scope. Turning off placement preserves cleanup for
existing scoped reservations. Drain those reservations before removing or replacing the account scope.

Ledger projection consumes the origin from the authorized Ledger event stream and records the
first projection's origin with its event identity. A conflicting replay is dead-lettered.
An ordinary journal cannot consume a synthetic reservation, and a synthetic journal cannot
consume an ordinary reservation. Alert on projection conflicts and reconcile the Ledger,
Balance and released-cover evidence before resuming the fixture.

### Customer MCP balance reads (ADR-0383 D4)

The dedicated internal GET route accepts a customers-realm balance token with one audience,
one read scope, one account and one connection. Keycloak verifies the original customer DPoP
evidence and live grant, then binds the downstream token to the MCP workload certificate.
Balance-service compares the token thumbprint to the authenticated native TLS peer and checks
current account ownership and grant status before returning any balance. The balance reader
uses its own identity for the grant check. The application defaults to disabled. The shared
sandbox enables the issuer and Balance on their private listeners for verification before
publishing the customer MCP route. Balance still requires the current connection-bound grant
and a token bound to the native TLS peer. The private transport and authorization checks
remain mandatory when the public MCP route is enabled.

| Threat | Control | Verification |
|--------|---------|--------------|
| A copied token is used from another workload | Native TLS peer validation and exact token certificate thumbprint | `McpBalanceReadIdentityTest` and the local MCP read journey |
| Valid credentials are used for another account or connection | Exact scoped JWT claims, current owner lookup and live connection-bound grant check | `McpBalanceReadIdentityTest` and `McpClientGrantResolverTest` |
| A token outlives a revocation | Check the grant on every balance read and deny when ownership or grant state is unavailable | The local MCP journey revokes the connection then verifies denial with the same access token and refresh family |
| A read token reaches a money-moving route | Dedicated customer tenant and path, read-only scope and separate authorization for staff and payment routes | The dedicated grant and route contracts pin the issuer, audience, scope and account |

Enablement requires a trusted workload certificate, approved routes and network policy, and
tested issuer and grant availability. A read admitted before revocation may finish. The next
read checks the current grant.

The Balance reader calls Delegation's private TLS 1.3 listener and validates its DNS identity
and configured CA. Delegation still requires the dedicated reader's staff token and authorizes
the live grant check separately from the issuer's request to mint a read permit.

## 4. STRIDE analysis

| # | Element | Threat (STRIDE) | Mitigation | Residual |
|---|---------|-----------------|------------|----------|
| S1 | REST/port in | **Spoofing** — unauthenticated caller posts a credit/debit, or forges identity | OIDC bearer JWT (Keycloak) rejects anonymous callers; role-gated mutations; OPA fine-grained authz (ADR-0018/0034) now **enforced** on every balance endpoint | Shared `openbank-services` client identity does not distinguish M2M callers; REST transport mTLS is not enforced (#1914) |
| T1 | Cover check | **Tampering** — manipulated request authorizes an unfunded debit / negative balance | Server-side overdraft evaluation against stored limit; available = booked − holds + overdraft; optimistic locking / row versioning; per-currency rows; pure-domain, unit-tested | Low |
| T2 | Balance rows | **Tampering** — direct DB mutation desynchronizes from ledger | App-only write path; DB creds in Vault (ADR-0017); **Phase A reconciliation** detects drift vs ledger deposit-control per currency | Drift detected, not prevented — by design (projection); Phase D cutover hardens |
| R1 | Movements | **Repudiation** — actor denies a balance change it applied | AuditEvent per credit/debit/hold; movements carry origin/actor + idempotency key; outbox event with correlation id; reconciliation run timestamped/persisted | Strengthen with signed audit (ADR-0029) — *planned* |
| I1 | Reads | **Information disclosure** — balance harvesting across accounts/pockets | AuthZ scoped to account owner/role; per-account server-side scoping; no bulk export/enumeration; JWT required. **A1 (issue #628):** `X-Customer-Party-Id` triggers M2M ownership lookup via `AccountServiceClient`; mismatch → 404 (existence oracle protection). **#17816:** the header's absence no longer skips the check for a customer-acting caller — `BalanceResource.ownershipRefusal` answers 404 when a verified `CUSTOMER_ACTING_CALLERS` service-account (customer-edge, azp-bound via `ServiceAccountIdentity.isOneOf`) omits it. OPA read-path (`balance.read`) now enforced | Low |
| I2 | Domain metrics | **Information disclosure** — domain metrics leak PII / enable per-account inference via high-cardinality labels | `DomainMetrics` low-cardinality contract (ADR-0077): the outbox-backlog gauge (`openbank.outbox.backlog`) is tagged only by `service="balance"` — never an account id, IBAN, currency-pocket value, balance, or party id. The gauge reads a read-only `count(*)` of PENDING/FAILED outbox rows refreshed off the Prometheus scrape thread by a scheduled tick (no per-scrape reactive query); `/q/metrics` is cluster-internal | Low |
| D1 | Reconciliation / writes | **DoS** — hold exhaustion / write storm / expensive tie-out scans | Rate limits; idempotency drops retries; per-currency aggregation; scheduled reconciliation cadence; reactive non-blocking stack | Gateway rate-limit — infra scope |
| E1 | Roles | **Elevation** — read role triggers a debit / raises own overdraft | Deny-by-default; explicit role for money movement; cover check cannot mutate; OPA now enforced (a viewer/read-only reason never grants `balance.credit`/`balance.debit`) | Low |
| T3 | Ledger client | **Tampering / spoofing of source** — projection trusts a forged ledger response | Reconciliation compares against ledger as golden source and flags mismatch; the configured ledger REST URL uses HTTP, so this hop has no mesh-authenticated transport | mTLS/service-identity hardening — infra scope (#1914) |

## 4a. Four-eyes approval (ADR-0155) — STRIDE supplement

Both `POST /{accountId}/credit` (`balance.credit`) and `POST /{accountId}/debit`
(`balance.debit`) are money-path actions OPA (`rest.rego`) can flag `four_eyes_required`. New
endpoint `PATCH /api/v1/balances/approvals/{id}` lets a DIFFERENT operator decide the resulting
`PendingApproval`; the maker retries the original credit/debit call with an `X-Approval-Id`
header. A single decide endpoint handles approvals for BOTH gated actions — `ApprovalStore.decide`
resolves by approval id regardless of which action created the pending record. Note both actions
also admit M2M callers, same as today — this mechanism does not change that.
`authz.four-eyes.enforce` was wired `false` in the rollout PR (mirroring the account-service
rollout, issue #413) with blocking as a deliberate follow-up flip (ADR-0155); **that flip has
landed** — `AUTHZ_FOUR_EYES_ENFORCE=true` ships on the deployed workload with machine-caller
exemptions in `rules.yaml: four_eyes.exemptions` (see the 2026-12-24 change-log entry, #15748).

This is also balance-service's **first** Redis dependency: a new namespace-local `redis`
Deployment/Service (`openbank-infra/gitops/components/balances/redis.yaml`) backs the
`RedisApprovalStore` producer — the service's existing money-movement idempotency (V8
`balance_movement` dedup ledger) stays DB-based and is untouched by this change.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` + OPA `@Authorize(action="balance.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own credit/debit request (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer, and `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real person |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different request | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding |
| **R**epudiation | No record of who approved a gated credit/debit | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself (Redis, TTL-bounded — see ADR-0155 Negative consequences: not yet a permanent audit trail) |
| **I**nfo disclosure | Approval id enumeration reveals account/action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a random id (`RedisApprovalStore`, not sequential) |
| **D**oS | Flooding `POST /{accountId}/credit`\|`/debit` to exhaust Redis with pending approvals | Bounded by the same rate-limit/idempotency controls as the gated endpoints themselves; each `PendingApproval` is TTL-bounded (86400s) so abandoned records expire |

**DFD update:** adds `Operator (checker) → PATCH /api/v1/balances/approvals/{id} → Redis
(approval:*)` alongside the existing `POST /{accountId}/credit`|`/debit` edges; the maker's retry
reuses the existing DFD edges. New same-namespace-only trust boundary: `balance-service pod →
redis.balances.svc:6379` (NetworkPolicy `redis-ingress-allow-list`, in-namespace callers only).
**Risk class:** integrity (segregation of duties) + confidentiality (approval record scope).
**Rollback:** set `AUTHZ_FOUR_EYES_ENFORCE=false` on the workload (or remove the env — the code
default is `false`, ADR-0155); flagged calls then execute without parking again and pending
approvals simply expire (TTL-bounded). The Redis deployment itself can also be deleted (nothing
else in balance-service depends on it).

## 5. Key invariants (must never regress)

- A debit is authorized only if `available ≥ amount` where `available` includes the configured
  overdraft headroom for that currency pocket — never beyond it.
- Balance is a **projection**: on divergence, the **ledger wins** (ADR-0039); reconciliation must flag,
  never silently "fix" toward the projection.
- **Idempotency is critical** — a duplicate credit/debit on retry must be impossible. Enforced on the
  direct path by the `balance_movement` dedup ledger (PK `(account_id, currency, reference_id,
  operation)`, V8), whose marker insert and balance mutation share one transaction — so a Kafka
  at-least-once redelivery or a saga retry that replays a referenceId is a no-op. Mirrors
  `ledger_projection_event` for the projection path (ADR-0039 Phase D).
- Reconciliation ties out **per currency** against ledger deposit-control accounts (2100–2103).
- Reconciliation compares **on the ledger's value-date basis** (ADR-0178): the sub-ledger figure is the
  materialized booked balance minus the future-value-dated tail (`Σ bookedAmount − Σ delta with
  entry_date > asOf`), mirroring the ledger trial balance's `entry_date <= :asOf`. A future-value-dated
  journal (booked now, effective later) must be excluded on **both** sides until its value date, or the
  control raises a self-resolving false drift for the whole pre-value-date window — masking a genuine
  mismatch and eroding trust in the control (a value-date gap is *sustained*, so the ADR-0160 `for:`
  dampener does not contain it). Anchoring on the materialized `balances` (not on the audit sum) keeps
  the tie-out able to catch a `balances`⇄projection-audit desync — it is not blind to a broken write
  path (T2).
- **The future-value-dated pipeline is published, never subtracted** (ADR-0178 Phase 3). The
  reconciliation reports `futureValueDatedPipeline` per currency — the same `Σ delta with
  entry_date > asOf` tail the value-date basis already excludes — so an operator sees the expected
  upcoming movement instead of an unexplained gap between the tie-out figure and the raw materialized
  total. It must stay **read-only and out of the drift arithmetic**: both sides of the tie-out already
  exclude that tail, so folding it into `difference` would double-count and re-create the false drift
  Phase 1 removed, while *subtracting* it from a genuine mismatch would let a real divergence hide
  behind an outstanding pipeline. The remaining `difference` is therefore UNEXPLAINED drift by
  construction — that, plus the ADR-0160 sustained-duration `for:` clause, is the alerting signal.
  Locked by `BalanceReconciliationServiceTest` (a purely future-value-dated batch raises zero drift; a
  genuine shortfall still drifts while a pipeline is outstanding) and by `BalanceReconciliationAsOfIT`
  against a real database.

## 6. Open items / follow-ups

- ~~Confirm authz annotations vs OPA coverage on money-moving endpoints (see §3 finding); enforce
  OPA authz on balance read + write + cover paths (ADR-0034) — currently advisory.~~ **Done** (ADR-0034
  Phase 5, issue #266): every endpoint carries `@Authorize`, `AUTHZ_ENFORCE=true` in gitops. Follow-up:
  per-caller SERVICE identity so OPA can distinguish settlement-service from other M2M callers on
  `balance.credit`/`balance.debit` (see §3 residual risk).
- Signed audit / evidence bundle (ADR-0029 D2) for movement non-repudiation.
- ~~Phase D: cut the projection over to ledger-emitted `AccountBookedChangedEvent` (ADR-0039),
  retiring any independent balance write path.~~ **Done 2026-06-17** (Phase D-2): projection enabled
  as the sole booked-mover; the transaction saga's direct debit/credit is removed (see change log).
- Mutation testing (pitest) on overdraft + reconciliation math (ADR-0030 D3).
- Four-eyes now has the *mechanism* wired (§4a) but not enforced (`authz.four-eyes.enforce=false`)
  on `balance.credit`/`balance.debit` — flipping it is a deliberate follow-up once the
  maker/checker runbook is reviewed, tracked under issue #413.

## 7. Change log

- **2026-12-01** — #17816: the three balance reads no longer treat an absent `X-Customer-Party-Id` as a
  non-customer read when the caller is customer-acting. `BalanceResource.ownershipRefusal` returns 404 for a
  verified `CUSTOMER_ACTING_CALLERS` service-account (customer-edge; identity from the verified `azp` via
  `ServiceAccountIdentity.isOneOf`, never the username claim) that omits the header. Staff and named machine
  readers are unchanged. Customers-realm tokens reach only `McpBalanceReadResource`, which always checks ownership.
  Row I1 updated. Rollback: revert the commit (no schema or config change).
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `balance_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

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

- **2026-09-06** — Hold placement is now replay-safe (#8351, ADR-0287). `placeHold` checks the
  caller-supplied natural key (accountId, currency, referenceId) before reserving and replays the
  original hold on a retry — previously a retried `POST /{accountId}/holds` reserved TWICE, keeping
  customer funds unavailable until expiry or release. `uq_balance_holds_reference` (V14) is the race
  backstop; a lost race re-reads the winner's row. No new caller, endpoint or privilege. Rollback:
  revert + `DROP INDEX uq_balance_holds_reference`.
- **2026-09-04** — Balance domain events now travel through the transactional outbox
  (`balance_outbox` + `balance-outbox-out`) instead of a direct `@Channel("balance-events-out")`
  emitter (#8510). The write moved into the repository layer: `HoldRepository.saveWithEvent` /
  `releaseWithEvent`, `BalanceMovementPortImpl` and `LedgerProjectionPortImpl` persist the event
  row in the SAME transaction as the state change, so a crash can no longer lose an event after
  the commit nor announce a mutation that rolled back. The topic (`openbank.balance.events`), the
  payload bytes and the consumer-visible shape are unchanged — the direct channel was removed so
  that one topic has exactly one (atomic) writer. **No new caller, endpoint, topic or privilege**;
  the change strengthens integrity/atomicity of an existing flow. Rollback: revert; the service
  returns to dual-write publishing.

- **2026-09-02** — Doc correction, no behavior change: §3 and the S1 residual named three controls
  by names that do not exist in the tree. (1) The `@PermitAll` regression guard was credited to
  `BalanceResourceSecurityTest`, but no such class exists in Kotlin source — the guard is real and is
  `BalanceSecurityContractTest`, which asserts by reflection that no `BalanceResource` /
  `ReconciliationResource` endpoint is `@PermitAll` and that every one carries `@RolesAllowed`.
  (2) The write endpoints were described as `@RolesAllowed(SERVICE, ...)`; the constant is
  `Roles.API` (`ROLE_API`). `ROLE_SERVICE` is a dead name granted by no realm and defined in no
  `Roles` constant — it was the M2M role until #2442 made the M2M role real, and the resource,
  `Roles.kt` and `balance_rest_ext.rego` all say so. (3) The residual risk credited "the SERVICE
  rule"; the policy has no SERVICE rule and can have none, because `AuthorizeInterceptor` never
  emits a `SERVICE` principal type — the rule that admits the shared M2M client is
  `service-balance-m2m`, matched on `input.principal.id`. **The residual risk itself is unchanged
  and still holds**: all six verified in-repo M2M callers share the `openbank-services` client, so
  the policy is scoped to an action-class and not to a specific caller. Only the names were wrong.
  No DB, schema, endpoint or policy change; the mitigations described are all in place.

- **2026-08-26** — The operator approval inbox gains a bounded, read-only
  `GET /api/v1/balances/approvals` edge. It returns pending approval workflow metadata
  (random id, action, resource id, maker id and creation time) only to `ROLE_OPERATOR` or
  `ROLE_ADMIN` callers behind the existing OPA boundary. Results are capped at 200 and ordered
  oldest first; the endpoint cannot decide or execute an approval. Existing maker/checker
  separation, one-time execution and 24-hour Redis TTL controls remain unchanged. **Risk class:**
  confidentiality of operator workflow metadata and bounded Redis read load; no new caller,
  service edge or money mutation. Rollback: remove the GET route and let the admin UI report this
  source unavailable; balance posting and approval decisions are unaffected.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or control bypass: downstream controls still see the journey. It prevents synthetic activity from becoming indistinguishable before a downstream persistence/event boundary; a fleet gate now requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-05** — Prohibit the customer-edge M2M principal from balance writes (#3734). The
  `operator-balance-write` ext rule was role-only, and `rules.yaml`'s `role_action_matrix` grants
  the balance writes (`hold`/`holdRelease`/`credit`/`debit`/`initialize`/`reconciliation.run`) to
  `ROLE_OPERATOR`. Two realm service accounts carry that role and are classified HUMAN by
  `AuthorizeInterceptor`: `service-account-openbank-services` (shared backend client — a
  legitimate writer, graduated via `service-balance-m2m` + `shared_m2m_write_prohibition`) and
  `service-account-openbank-edge` — customer-facing, and since 2026-08-02 genuinely reachable from
  the public edge (the entry above). A role-only rule plus the matrix grant therefore handed the
  *internet-reachable* edge identity the fleet's money-moving primitives (`balance.credit` /
  `balance.debit`) — the exact escalation class fixed for interest in #3698. Fleet caller audit:
  customer-edge only ever GETs `/api/v1/balances/{accountId}` (three call sites in
  `CustomerEdgeResource.kt`); no edge write path exists. The tightening is two-layered:
  `operator-balance-write` and `supervisor-overdraft-limit` now exclude every `service-account-*`
  principal, AND an edge-scoped `prohibited` clause vetoes all seven write actions at the allow
  head — so neither the matrix grant nor any future reason can admit the edge to a write. The
  veto is deliberately edge-scoped, not interest's all-service-accounts shape: the shared client
  IS a legitimate writer here. Reads untouched. Falsified by `balance_rest_ext_test.rego`
  (stripping either layer turns 7 of 12 tests red); the ext moved from a generator heredoc to a
  standalone `balance_rest_ext.rego` so `opa test` can load it (interest/delegation pattern).
  Rollback: revert the ext to the pre-#3734 shape — no live caller is lost, as no edge write
  path exists.
- **2026-10-04** — **The Envoy Gateway path for `/api/v1/balances` is staged alongside
  ingress-nginx (ADR-0324 Phase 4).** `components/balances/httproute.yaml` and the
  `balances-api` Ingress coexist; DNS still points to nginx. The eventual cutover retains
  the path and the service's OIDC/OPA checks. D1 changes when DNS moves:
  `limit-connections: 10` (concurrent connections per client IP) has no Envoy Gateway
  equivalent. It is replaced by the same per-client request rate (20/s), a listener-wide
  connection limit on `https-api`, and a per-backend circuit breaker. **Residual-risk delta:**
  one client can hold more than 10 concurrent connections, bounded by the listener total
  and the per-backend circuit breaker.
  This was accepted because the archived controller is the larger risk (ADR-0324 Phase 4
  amendment). `balance-service-ingress-allow-list` gains `TCP:8103 FROM envoy-gateway-system`
  (generated). The ingress-nginx rule stays until Phase 5; the Gateway listener and its
  connection policy must be verified before the DNS switch.
- **2026-08-02** — **balance-service is now genuinely reachable from the public edge**, and the
  honest framing is that the *intent* did not change while the *reality* did. `accounts/accounts-api`
  had declared `api.open-bank.tech/api/v1/balances` since the Ingress was written, so the exposure was
  always designed and threat-modelled as public — but an Ingress backend resolves only inside its own
  namespace, and it named `balance-service` in `accounts`, where no such Service exists. The path
  returned **503 for ~60 days** and nginx logged `no object matching key "accounts/balance-service"`
  ~1,700×/hour. The route now lives in `components/balances/ingress.yaml` beside the Service it
  targets (the shape `payments-api`/`sanctions-api` already use on this host).
  **Trust-boundary delta:** `balance-service-ingress-allow-list` gains one derived rule,
  `TCP:8103 FROM ingress-nginx` — the first non-`openbank-*` namespace admitted to the service port.
  Without it the fix would have swapped the 503 for a hang, so it is load-bearing, not incidental;
  it was produced by `gen-network-policies.py` (which derives ingress-nginx edges from Ingress
  backends) rather than hand-written, and no other component's policies moved.
  **Why the residual risk does not move:** every §4 mitigation on S1/I1/E1 is authn/authz at the
  application layer — OIDC bearer JWT, role-gated mutations, OPA enforced on every endpoint, and the
  A1 `X-Customer-Party-Id` ownership scoping — none of which depended on the caller being in-cluster.
  This is the same posture `account-service` already carries on the same host and the same Ingress
  class. D1 (DoS) is the one row that changes in practice rather than in principle: the new Ingress
  carries the same `limit-rps: 20` / `limit-burst-multiplier: 3` / `limit-connections: 10`
  annotations as its three siblings, deliberately identical so one host does not present four
  different limits depending on which path a client happens to hit. The pre-existing
  "Gateway rate-limit — infra scope" residual is now actually exercised instead of theoretical.
  **What this does NOT change:** no application code, no schema, no role, no OPA policy, no
  in-cluster caller. Rollback is deleting `components/balances/ingress.yaml` and re-running the
  NetworkPolicy generator; the path returns to 503, which is where it has been all along.

- **2026-07-12** — Wired the four-eyes (maker-checker) enforcement *mechanism* (ADR-0155) onto
  `balance.credit`/`balance.debit`, mirroring the account-service rollout (issue #413). New
  ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`) (`RedisApprovalStore` producer) and `PATCH /api/v1/balances/approvals/{id}`
  checker-decide endpoint (`@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)`, `@Authorize(action =
  "balance.approval.decide")`); two new exception mappers (`SelfApprovalNotAllowedMapper` → 403,
  `InvalidApprovalStateMapper` → 409). Also adds balance-service's **first** Redis dependency (a
  new namespace-local `redis` Deployment/Service under `openbank-infra/gitops/components/balances/`
  plus a `redis-ingress-allow-list` NetworkPolicy, same-namespace-only) — the pre-existing DB-based
  movement idempotency (V8 `balance_movement` ledger) is untouched. STRIDE supplement added in §4a
  above. **`authz.four-eyes.enforce` stays `false`** — no behavior change to any existing request;
  this PR only wires the mechanism. Rollback: revert the commit (no DB/schema change on the balance
  schema; `ApprovalStore` records live in the new Redis with a TTL; the Redis deployment can also be
  deleted, nothing else depends on it).
- **2026-06-19** — A1 defense-in-depth (issue #628): added per-account ownership check on `getBalances` /
  `getBalance` via new `AccountServiceClient` (M2M REST call to account-service). When the caller
  supplies `X-Customer-Party-Id` the returned balance is scoped to the requesting party — mismatch
  or unknown account → 404 to deny existence oracle. Operator/service callers without the header are
  unaffected. NetworkPolicy updated to permit `balances→accounts` egress. STRIDE row I1 updated.
- **2026-06-17** — ADR-0039 Phase D-2 cutover: flipped `openbank.balance.projection.enabled` ON.
  The balance `bookedAmount` is now derived **solely** from the ledger's `AccountBookedChanged`
  projection (`LedgerProjectionConsumer` → `LedgerProjectionService`); the transaction saga no longer
  debits/credits balance directly (coupled transaction-service PR). The projection apply is idempotent
  (`ledger_projection_event` dedup on `(journalEntry, account, currency)`) and, as it applies the delta,
  releases the originating payment's cover hold (`referenceId == transactionId`) — this is what closes
  the overspend window during the saga-debit removal (invariant §5). Touches **integrity**: `bookedAmount`
  becomes eventually consistent (projection lag), but overspend stays prevented synchronously by holds
  (the cover decision runs at payment time, not on `bookedAmount`). **Deploy in lock-step** with the
  transaction-service change — running the saga debit and this projection together double-counts the
  booked movement. Rollback: set the flag back to `false` (and re-enable the saga debit). Config-only
  change; no DB/schema/flow/boundary change.
- **2026-06-11** — Added the outbox-backlog gauge (`openbank.outbox.backlog`, tagged only by
  `service="balance"`) + `countProcessable()` on the outbox port (ADR-0077 / ADR-0079). New STRIDE
  row **I2**: domain-metric cardinality. The gauge exposes only a read-only count of processable
  (PENDING + FAILED) outbox rows — never an account id, IBAN, currency-pocket value, balance, or
  party id — and the count is refreshed on a scheduled `suspend` tick (off the scrape thread), so a
  Prometheus scrape never triggers a reactive DB query. **This change also wires Micrometer's
  Prometheus registry** (`quarkus-micrometer-registry-prometheus`): balance-service previously had
  **no MeterRegistry**, so the shared `DomainMetrics` was a silent no-op — the gauge now actually
  emits and the service gains a `/q/metrics` surface (cluster-internal). No new external trust
  boundary, endpoint, or data flow; the metrics surface is internal-only. Risk class =
  **confidentiality** (metric-label leakage), mitigated by the low-cardinality `DomainMetrics`
  contract + `BalanceOutboxBacklogGaugeTest`. No DB or schema change; rollback = revert the commit.
- **2026-06-08** — Closed the credit/debit idempotency gap on the direct money-movement path
  (`BalanceUseCase.credit/debit`, used by the transaction saga; surfaced by the welcome-bonus work,
  which newly exercises the credit leg). The path was idempotent only at the saga entry point; a
  Kafka redelivery or a saga retry after a crash between the COMPLETED write and the event ack could
  replay a referenceId and double-apply. Added the `balance_movement` dedup ledger (V8) keyed by
  `(account_id, currency, reference_id, operation)` and a `BalanceMovementPort` whose marker insert +
  balance mutation share one transaction (mirrors R1 / invariant §5, and the `ledger_projection_event`
  pattern); the event is published only on first application. Concurrent duplicates are also blocked
  by the PK constraint + the balance row version. Additive DDL only; no new flow/surface/boundary.
  Risk class = **integrity** (double credit/debit on a money-path balance). Rollback:
  `DROP TABLE balance_movement` (only with the credit/debit path quiesced — see migration note).
  Implemented + verified live in PR #590.
- **2026-05-30** — Reframed around ADR-0039 (balance as projection of ledger): added projection/
  reconciliation assets, `BalanceCoverPort` spend-authorization surface, overdraft (N2) invariants,
  ledger-client trust boundary. No new runtime surface — documentation/governance pass.
- **2026-05-30** — Added `balances_seq`, `balance_holds_seq`, `balance_outbox_seq` (Hibernate fix);
  added `assertj` test dep for the guard. Additive DDL only — no new flow/surface/boundary.
  Risk class = **availability** (missing sequence breaks all balance writes), mitigated by
  the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`). Rollback: `DROP SEQUENCE`.
- **2026-09-05** — Input validation hardened on the reconciliation trigger
  (`POST /api/v1/balances/reconciliation`): a blank `asOf` now means "omitted" and a malformed one
  is rejected as 400 (`IllegalArgumentException` via libs-runtime `CommonExceptionMappers`) where a
  raw `DateTimeParseException` previously surfaced as 500. Found by the api-fuzz lane (#8832).
  No new surface, role, or data flow — same endpoint, same authz, tighter input handling.
  Risk class = **availability/information disclosure** (500s on an operator control endpoint).
  Rollback: revert the guard; no stored data or schema changes.
- **2026-09-21** — **Two per-service identities on the balance writes (#10486 batch 2).** `service-transaction-balance-hold` (`service-account-openbank-transaction`: `balance.hold` + `balance.holdRelease`) and `service-settlement-balance-move` (`service-account-openbank-settlement`: `balance.debit` + `balance.credit`), each gated on `input.principal.id`. No RBAC change: `BalanceResource` already admits `ROLE_API` on all four writes, which means OPA was — and is — the whole control for any ROLE_API caller; `balance_rest_ext_test.rego` now proves another ROLE_API service account is DENIED all four, each identity is denied every other balance action (incl. `initialize`, `overdraftLimit`, `reconciliation.run`, `approval.decide`), and neither rule admits the shared client. Removing either `principal.id` line turns 3 tests red. `AUTHZ_ENFORCE` is `"true"` for balance-service in gitops. Rollback: revert together with the callers.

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

## Atomic ledger projection and reservation consumption

**Threat:** a payee event could release the payer's hold before the payer debit was projected,
or a committed projection could lose its subsequent hold release. Either breaks the spendable
balance invariant. A hold or overdraft update prepared from an older balance could also overwrite
a concurrent ledger movement despite Hibernate versioning, because the repository loaded a newer
entity and copied old amounts onto it.

**Controls:** lock the account/currency pocket, then commit the booked delta, projection marker,
matching account/currency/transaction cover release and outbox records in one transaction. A
redelivery skips the booked delta and can finish an older partial cover release. Snapshot-based
hold and overdraft writes compare the expected domain version before copying amounts; Hibernate
optimistic locking protects changes after that comparison. A conflict rolls the transaction back.
Explicit hold release rechecks the active hold while holding the same pocket lock, and replays an
already released hold without changing another reservation or emitting another release event.

**Evidence:** `ProjectionCoverAtomicityIT` exercises payee-first delivery, failed release-outbox
persistence and old partial-write redelivery against PostgreSQL. `HoldSnapshotConcurrencyIT`
interleaves a ledger credit between a snapshot read and a hold/overdraft write.

**Residual risk:** these controls do not reconcile historic balance drift or prove that every
producer uses the ledger as its sole booked-money writer. Reservation consumption assumes the
journal transaction reference identifies the covered movement. Authorization, DLQ replay and
ledger reconciliation remain required operational controls.

## Pocket lock wait and ordinary hold expiry (#19254)

**Threat:** a hold waited on the pocket lock with no limit. The payment caller gives up after 3 seconds and retries, and a hold that landed afterwards reserved funds the failed payment never released. An ordinary hold past `expires_at` also stayed reserved, because no job released it.

**Controls:** the hold transaction sets `lock_timeout` to 2 seconds and answers 503 when the lock is not taken. Nothing is reserved. `balance-ordinary-hold-expiry` releases ordinary holds past `expires_at` through the same locked release as an explicit release, so a hold already captured is not released twice. Holds with no expiry, legal holds, and synthetic holds are not selected. A hold the release path cannot see is skipped, so one such hold does not roll the tick back.

**Evidence:** `OrdinaryHoldExpiryIT` drives the real scheduler and races expiry with ledger cover consumption. `HoldLockTimeoutIT` holds the pocket row and asserts the hold answers 503 and reserves nothing.

**Residual risk:** a caller that does not retry a 503 leaves the payment failed and the funds free, which is the intended outcome of the timeout.


## Ledger-projection reservation identity

The settlement named M2M client now additionally receives `balance.hold` through
`service-settlement-balance-cover`. The grant requires the exact settlement service principal
and the validated user/service-account principal type. This is necessary for payer-cover
reservation before journal posting; the former debit/credit-only grant rejected that first step.
Legacy debit/credit grants remain for existing workflow histories. No `balance.holdRelease`,
initialization, overdraft, reconciliation or approval-decision permission is added. A compromised
settlement credential can reserve funds as well as perform its existing legacy movements; it
cannot directly release cover when a journal outcome is uncertain. Ledger projection remains
the owner of reservation consumption.

Policy tests assert reservation admission, deny other balance actions and unrelated principals,
and reject the wrong principal type. They do not prove token issuance or the full distributed
workflow. Roll back this grant only after disabling new ledger-projection originations and
draining their workflows; otherwise the cover step will be denied again.

## Failed projection records

With projection enabled, malformed JSON and malformed booked-change events fail processing
and are parked by the configured Kafka dead-letter handler instead of being acknowledged as
successful. The DLQ explicitly serializes String values without JSON-string wrapping so the
original payload remains available for diagnosis and controlled replay. Existing topic and
write ACL declarations are retained. Operators must correct the cause before replay and retain
the original journal/account/currency identity used for deduplication.

`LedgerProjectionDlqIT` verifies two poison records reach the real broker's DLQ unchanged,
then a valid event and its acknowledged redelivery apply one booked movement and consume
matching cover. This does not prove upstream ledger delivery, OIDC enforcement or a full
settlement workflow.

### 2026-10-04 — Inbound amount and currency validated as kernel `Money` (#11604)

**Tampering / input validation.** Every balance write now builds a kernel `Money` with
`Money.parseInbound` in `BalanceResource` before the hold's `(accountId, currency, referenceId)`
replay lookup (ADR-0287), the credit/debit `referenceId` movement marker (V8), any write and any
outbox event; the use-case commands carry `Money`. Before, an amount the currency cannot hold
(`10.005 EUR`, `1000.5 JPY`) was reserved or booked as a sub-minor-unit figure, any string became
a currency pocket (`/initialize` with `XYZ` answered 201), an amount beyond `NUMERIC(19,4)` failed
only at the database (500), and — the sharpest case — a **negative or zero credit/debit answered
200**: a negative credit lowered the booked balance with no overdraft guard and a negative debit
raised it. Each now answers **400 `AMOUNT_SCALE_EXCEEDED` / `CURRENCY_UNSUPPORTED` /
`VALIDATION_ERROR`** (libs-runtime `InvalidMoneyExceptionMapper`, or `ValidationFailure` for the
sign rule), naming the field and never echoing the value, with nothing reserved, booked, marked
or announced; the `referenceId` stays free. A negative overdraft limit is refused the same way.

**Kafka.** `ledger-events-in` builds the `AccountBookedChanged` delta as `Money`, and
`balance-init-in` the `AccountCreated` currency as `CurrencyCode`; a refusal is rethrown and
parked by the configured dead-letter strategy, so a malformed upstream event cannot book a
sub-minor-unit delta, create a phantom pocket or initialise a balance in an unsupported currency,
and cannot wedge the channel. `balance-init-in`'s DLQ now also serialises String values without
JSON-string wrapping, matching `ledger-events-in`. Proven against a real broker by
`BalanceConsumerMoneyDlqIT`; REST by `BalanceMoneyBoundaryIT`.

**Residual.** Read paths do not build `Money` (balances are served from the `NUMERIC(19,4)`
columns), so a stored row cannot fail to load; a sandbox read-only check on 2026-10-04 found no
off-scale amount or non-ISO currency in `balances`, `balance_holds`, `balance_movement` or
`ledger_projection_event`. The `Balance` aggregate itself still holds `BigDecimal` fields.
No new endpoint, caller, privilege or event. Rollback: revert the commit.

### 2026-10-06 — Customer opt-in low-balance alerts (ADR-0333)

The customer-edge checks direct account ownership before reading or writing one pocket's alert
threshold; a delegated balance reader cannot opt in the owner. Balance-service independently checks
account-service ownership against the JWT-derived party header. OPA grants the new alert actions
only to the edge service identity, with a deny rule for every other identity. Threshold and rearm
margin pass the kernel `Money` parser before persistence. The setting is absent by default, and the
event evaluator is separately disabled by default during rollout.

`BALANCE_UPDATED` is only a wake-up. The evaluator first finds an enabled setting, checks current
ownership, then locks the current pocket and setting in a fixed order. It computes effective
available funds after future-dated credits, applies downward crossing, hysteresis and cooldown,
and commits the state transition with a stable-key inbox request in the same balance outbox
transaction. Late or replayed balance events therefore do not reuse their stale amount or create a
second alert. The inbox copy includes no amount, account number or link; the customer reads current
balance through the authenticated account route. An ownership mismatch produces no alert. Broker
or notification-service failure leaves the outbox retryable; the notification consumer deduplicates
the stable request key.

Residual risk: account ownership is checked immediately before the balance transaction but is not
locked across services, so a transfer in that interval can race the decision. The customer-facing
inbox still enforces party-scoped reads. The first rollout uses inbox only; a generic push and
verified account deep link require a separate app-route contract and provider capacity proof.
Rollback: disable `openbank.balance.low-alerts-enabled`, let pending outbox requests drain or
reconcile them, then revert code. The preference table can be retained for later restoration; the
V16 migration contains its explicit drop sequence.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

## Active-holds read boundary

`GET /api/v1/balances/{accountId}/holds` adds a read of hold ids, amounts, currencies,
reasons, references and lifecycle timestamps for agent-service's `get_balance_holds` tool.
Cross-account disclosure reveals financial metadata even though this endpoint moves no money.
The handler retains the sibling read role gate (API/viewer/operator/admin) and `balance.read`
OPA check. With `X-Customer-Party-Id` from trusted customer-edge, the account-service owner must
match; unknown accounts and mismatches receive the same 404. Without that header this is the
existing service-reader path: header absence is not proof of retail ownership. Do not treat
coarse ROLE_API admission or test identities as evidence of a verified production caller.

The repository excludes released holds and expiry at/before the injected service clock.
It does not release the expired reservation or change available/reserved balances, and emits no
outbox event. Consumers must not infer released funds from an absent row. Tests cover real
HTTP/DB filtering and unchanged rows, anonymous/wrong-role rejection, and owner-guard delegation;
consumer/provider Pact replay pins the response and the missing-identity refusal. These checks
do not replace review of trusted header provenance, live OPA policy or production credentials.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-14 - tax-reporting-service caller wired in the deployed manifest (#16074)

The network policy now admits the `tax-reporting` namespace, and tax-reporting-service's manifest names `BALANCE_SERVICE_URL=http://balance-service.balances.svc:8103`. The read is the CRS/FATCA statement `asOf` balance under `service-account-openbank-tax-reporting` (ROLE_API), already admitted in `balance_rest_ext.rego`. **Residual risk, accepted and tracked:** balance-service has no private-CA mTLS listener, so this hop carries the bearer token in plaintext inside the cluster, like its five existing callers (customer-edge, agent, mcp, statements, payments). The new line is declared as V9.1 debt in `.github/asvs-l3-baseline.txt`. Retiring it means adding an 8443 client-auth-required, bearer-only listener (#16075). Mitigations in the meantime: the namespace-scoped ingress allow-list, an OPA decision pinned to the principal id, and a short-lived Keycloak token. A replayed token only reaches the reporting read it was issued for.

### ADR-0380 B2 branch attribution

Trust only AccountCreated's context from the existing ACL-protected account topic. A journal cannot select an
account's branch. Validate context before dedup and cover release; reject changed replay facts. Database outages
and missing cross-topic context retain the original unacknowledged record and retry; malformed or conflicting
business facts go to the configured per-channel DLQ. Reconcile books independently so equal/opposite wrong-book
postings cannot hide behind a balanced bank total. Unknown history and failed/freshness-lapsed captures do not
establish readiness. Synthetic contexts are excluded from the BUSINESS control. Context is organizational data,
with no national identifier or customer name in the new register or report.

## ADR-0380 B2: attributed cash and inter-branch clearing

Transaction pins the authoritative account contexts before starting its payment workflow. A known branch cannot be paired with an unknown account or another bank. The new Account reader uses the named Transaction M2M client; its OPA grant is read-only and the adapter exposes only the id and booking context. Recovered activities use the stored route. Branch FX and transfers to unattributed legacy/home accounts fail closed pending their own route evidence.

Only the named Transaction principal can call the Ledger branch-payment endpoint. A durable key binds the bank, both account/book legs, dates, currency, amount, actor and synthetic origin. A row lock serialises competing retries; both journals, booked events and receipt commit in one transaction. A failed second book leaves neither money nor receipt. Receipt bindings and final journal ids are immutable. Ledger book registration rejects another bank. Existing journal reversals preserve book provenance; a generic reversal of just one clearing side creates a detectable reconciliation break and is not an approved inter-branch reversal workflow.

Independent reconciliation checks every book and bank, native-currency clearing positions and each payment pair's elimination; opposite corrupt pairs cannot hide in the bank net. Synthetic journals are excluded from BUSINESS controls. Reader/schema deployment precedes writers, no historic attribution is inferred, existing projection and branch launch restrictions remain. Rollback stops new writers and retains contexts, receipts, journals and evidence.

The branch workflow is a new Temporal type: dispatch is asynchronous and recoverable from a persisted pending row. Its holds do not expire during an uncertain posting; hold/post/complete retries remain durable. This deliberately retains the reservation while operational stuck-saga controls report an unresolved operation, rather than returning funds that Ledger may already have booked.

## 2026-11-25 - Private TLS transport for MCP balance reads

The shared sandbox adds a TLS 1.3 listener on TCP 8443 for MCP balance reads. The dedicated
ingress policy selects only MCP service pods in the platform namespace. Balance requires a
client certificate chained to the dedicated MCP client CA. MCP verifies the Balance server
against its configured CA, and Balance uses separate trust material for the Delegation HTTPS
connection. Certificate keys and nonce material are mounted or injected from managed Secrets.

A client certificate authenticates the transport peer. Customer authorization still requires
the application-level token and delegation checks. This rollout leaves the bound-read admission
flags disabled and adds no public route. The legacy listener and its existing callers remain,
so their recorded plaintext transport debt still applies. Missing or mismatched certificate
material can interrupt the private path. Before activation, verify that the deployed listener
rejects clients without the expected certificate and that the authenticated customer flow
succeeds. Roll back through GitOps and keep admission disabled.

## Shared Delegation authority listener

The Delegation HTTPS listener also admits the Customer Edge workload for native MCP authorization handoff. Delegation separates the two call paths by the exact workload principals and permitted operations. Balance requests its grant checks over this private listener with the dedicated staff read identity. Rollback removes the Customer Edge peer without deleting the authority listener.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-01 - Diagnostic read of the ledger postings behind a pocket (#17802)

**Information disclosure / elevation.** `GET /api/v1/balances/{accountId}/{currency}/movements` lists the dated ledger postings (signed delta, entry date, journal entry id, transaction id) behind a pocket's booked balance. It is a diagnostic, not a statement entry source: ADR-0035 keeps statement entries on transaction-service and the booked balance as the independent control, and this read lets a checker find postings with no customer-facing transaction. It has its own OPA action, `balance.movements.read`, not `balance.read`: `balance_rest_ext.rego` grants it only to statement-service's named machine client (`service-account-openbank-statement`, ROLE_API only) and to human operators/admins, and a prohibition at the allow head vetoes every other machine identity (customer-edge and the shared `openbank-services` client included) even against a role-matrix grant. `ROLE_API` remains in `@RolesAllowed` only so that the one ROLE_API-only machine passes RBAC; OPA is the identity control. Residual risk: while `AUTHZ_ENFORCE` is false somewhere, RBAC alone admits any ROLE_API caller. It is not a customer read: a request carrying `X-Customer-Party-Id` answers 404 outright and never reaches the database, instead of inheriting the "check ownership only when the header is present" rule of the existing reads (that inherited gap is tracked separately), and customer-edge composes explicit balance URLs, so it has no route here. **Denial of service:** bounded (`from`/`to` mandatory, page size coerced into 1..1000, total order on entry date then journal entry id, the row key within the filter). It cannot move money: the handler only reads `ledger_projection_event`. Rollback: remove the route.

**Review follow-up (#17802).** The 404 for a missing balance row now carries the stable `code: BALANCE_ROW_ABSENT`. statement-service closes a pocket at zero only on that exact code, never on a bare 404, so a renamed route, an ownership 404 or a proxy cannot be read as "no balance". The movements read refuses `to >= today` (accounting day), so offset paging never runs over a day that is still receiving postings.

## 2026-12-02 — Shared Delegation listener requests client certificates (ADR-0383 D3)

The Delegation HTTPS listener balance-service calls for grant checks now *requests* a client
certificate, and its ingress policy (`delegation-mcp-read-https-ingress`) also admits the
mcp-service workload. Nothing changes for balance: requesting a certificate is not requiring
one, balance's server-only TLS calls are admitted exactly as before, and the operations balance
calls are outside the MCP-only operations covered by the pinned-certificate check.
No new caller of balance, no new privilege, credential or event. Rollback: revert the Delegation
change; this service needs no change in either direction.

## 2026-12-08 — Protected funds and Balance-funded Ledger permits (ADR-0397)

**What changed.** Balance owns legal-attachment amounts (CZ o.s.r. §§304b, 307, 309): the one-off
protected allowance, effective-dated verified pack parameters, highest-balance account selection,
delivery-day priority with same-day pro-rata shares, and remittance dates. The API accepts
revisioned proceedings snapshots and authorises one exact Ledger posting. V18 retains protected
allowances, proceedings, attached accounts and disbursements as guarded evidence rows.

**Spoofing / elevation.** `balance.legal.apply` and `balance.legal.authorize` deliberately have no
OPA grant: their legal-process and payment-initiator machine identities are not provisioned, and
no Ledger inspection/permit/revocation grant is added here. With OPA enforced these integration
routes stay unavailable until those identities and grants land separately. The authenticated
principal, never a request-body field, is the recorded actor. Maker/checker release is different:
a human `ROLE_LEGAL_SUPERVISOR` may request and a different human `ROLE_LEGAL_APPROVER` may approve.
Those are their only new grants; base OPA excludes machines from matrix decisions and Balance also
vetoes machines explicitly. ADR-0399 step-up remains shadow, not enforcement.

**Tampering / repudiation.** Balance validates that the exact posting has the request transaction
id, debits only the requested amount from the attached pocket, and—for a remittance—credits only
the immutable creditor account. It stores the canonical SHA-256 and rejects changed transaction-id
replays across pocket, currency, amount, kind, proceedings, posting or actor. Permits are rebuilt
from stored evidence. Evidence rows cannot be deleted and status only advances.

**Fail-closed concurrency and release.** Decisions run under a per-debtor advisory lock and recheck
the balance version; RESERVING amounts close the decision/hold gap. A failed first permit request
may void only its own new record, never a replay. A PERMITTED debit remains held after expiry until
maker/checker approval. Ledger revocation answers from the journal first: BOOKED and OPEN leave
the hold untouched. Only REVOKED or NONE permits release. Both outcomes leave an immutable Ledger
revocation tombstone, so a later posting of the released transaction cannot book even if legal
enforcement is subsequently disabled or the pocket is unenrolled. The scheduler never releases;
it publishes `openbank_balance_legal_permit_overdue_unbooked` and logs overdue transactions.

**Creditor priority and privacy.** Remittance entitlement uses the gross pocket pool (seizable now
plus amounts already remitted), delivery-day rank and same-day pro-rata allocation, less what each
proceedings already received here. Re-asking cannot increase a share and protected funds are never
remitted. A second debtor on an attached pocket is refused so the per-debtor lock remains
sufficient. Stored proceedings data is limited to ids, dates and amounts; no legal reason codes or
creditor identities are stored.

**Residual risks / activation constraints.**
- A delivery date with no covering verified period uses the nearest verified value, including the
  earliest verified value before the first period, and marks the allowance provisional. The gauge
  and `BalanceLegalParameterProvisional` keep the gap visible. Once verified data arrives the sweep
  settles upward only; V18 prevents lowering protection.
- Highest balance is evaluated on the allowance's first use and fixed thereafter, with lowest
  account id breaking ties. Whether statute instead fixes that choice at order delivery remains an
  open legal question.
- Remittance dates are calendar days, only CZK is supported, and remittance without an internal
  creditor account is refused pending an outbound-payment design.
- Rollback disables new Balance wiring and Ledger legal enforcement before removing callers. Keep
  Balance evidence rows and Ledger journals, revocations and tombstones; do not rewrite history.


## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For balance-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied balance references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-11 — Dedicated machine identity for Ledger restriction calls (ADR-0397 D2, #16324)

**What changed.** `LedgerRestrictionPermitClient` (restriction inspection, permit issuance and
revocation) now authenticates as Balance's own Keycloak client `openbank-balance`
(`service-account-openbank-balance`, ROLE_API only) through the named oidc-client
`ledger-restriction`, with its secret from the `keycloak/balance-service` KV entry. Every other
outbound call keeps the shared `openbank-services` client. Ledger admits the three actions for this
principal only; `balance.legal.*` inbound grants are unchanged.

**Spoofing / elevation.** The new client carries no legal role and no staff role, and the Ledger
grant is bound to its client id. `LedgerRestrictionOidcClientIdentityWiringTest` fails if the
client falls back to the default (shared) filter or the named client loses its own secret.

**Blast radius / availability.** A leaked secret reaches only the three Ledger restriction actions
(see the Ledger threat model). The deployment env ref is `optional: true` so a sync before the KV
entry is seeded never crash-loops balance. Without the credential `LedgerRestrictionIdentity`
(`@Startup`) logs a WARN at boot, exports `openbank_balance_ledger_restriction_identity_configured`
= 0, and refuses every restriction inspect/permit/revoke call before it leaves the process (fail
closed: no permit, hold kept); every other Balance path is unaffected.

## 2026-12-23 — Direct credit reads account standing (#19363)

`POST /api/v1/balances/{accountId}/credit` now reads the existing account-service account resource before the first application of a reference. `ACTIVE` and `DORMANT` may be credited. `CLOSED`, `FROZEN` and `PENDING_ACTIVATION` publish `mayCredit: false` and answer 422 `ACCOUNT_NOT_CREDITABLE`; no money moves. An unreadable standing answers 503 `ACCOUNT_STANDING_UNAVAILABLE` and moves no money. Both answers are `DomainException` subclasses rendered by libs-runtime's shared mapper, so the wire `code` stays the catalogue value and no service-local mapper is added. A replay of a reference that already landed still returns the stored balance, so a lost response cannot be turned into a refusal after the credit. A settlement debit reversal is the other exception: `settlement-debit-reversal-<id>` of the same amount and currency restores `settlement-debit-<id>` on the same account after that debit landed, so a later standing refusal cannot leave the payer debited. A reversal reference whose debit never landed, or whose amount differs, still follows the standing check. The outbound call reuses the existing `account-service` client, M2M identity, and `ACCOUNT_SERVICE_URL`; no new credential, role, topic, or listener. Settlement-service is the caller that previously credited a payee without this check, and the caller whose debit reversal must still restore the payer.

## 2026-12-17 — Retire the redundant NGINX public API ingress path

The public API host is now served only through the shared Envoy Gateway HTTPRoute; this service's NGINX Ingress and its `ingress-nginx` namespace peer in the `balance-service`-ingress-allow-list NetworkPolicy are removed. This narrows the trust boundary: one fewer namespace can reach the service port, and the Gateway path keeps the same TLS, authentication and OPA authorization controls, which are enforced in the service and not at the edge. No new inbound or outbound call, credential, role, topic or API listener is introduced.

Residual risk: the per-client connection cap that NGINX applied (`limit-connections`) has no Envoy Gateway equivalent, so only the per-client request rate limit remains at the edge. Rollback is a revert of the change, which restores the Ingress and the policy peer; it does not by itself restore DNS.

## 2026-12-24 — Four-eyes enforcement flipped on (#15748)

`AUTHZ_FOUR_EYES_ENFORCE=true` now ships on the balance-service workload (gitops `openbank-infra/gitops/components/balances/balance-service.yaml`), and the service's `four_eyes_enforcement.allowlist` waiver is deleted from rules.yaml (fleet burn-down 22 → 19). A human caller's `balance.credit` / `balance.debit` request now PARKS: the `AuthorizeInterceptor` answers 202 with an approvalId against a durable `RedisApprovalStore` record, and the call executes only after a DIFFERENT operator decides it (`PATCH /api/v1/balances/approvals/{id}`) and the maker retries the byte-identical request with `X-Approval-Id` — one-time use (`markExecuted` flips the approval atomically; a replay of a consumed approval is refused) and fingerprint-bound (a tampered body re-parks as a fresh 202). Self-approval is refused in the store itself (`SelfApprovalNotAllowedException` → 403, the shared libs-runtime mapper). Gate: `four-eyes-enforce-deployed` (`check-four-eyes-enforce.py`) requires the env on EVERY workload running the image and fails on a stale, expired or far-dated waiver.

**Machine exemptions (rules.yaml `four_eyes.exemptions`, #15748 PR-1):** `balance.credit` / `balance.debit` are exempted for `service-account-openbank-settlement` (the settlement double-entry posting; door `service-settlement-balance-move`) and `service-account-openbank-services` (shared M2M client; door `service-balance-m2m`). Without the exemptions these automated flows would park on approvals no human ever filed — a self-inflicted outage of the settlement leg. Every human caller of the same actions stays FLAGGED, and the customer-edge identity stays fail-closed PROHIBITED on every balance write (opa-eval matrix in the PR, AZ-03: settlement credit ALLOW-unflagged, shared debit ALLOW-unflagged, human credit ALLOW-flagged, edge credit DENY, shared `balance.approval.decide` DENY).

**Residual shared-client blast radius (explicit for the money-path approvals):** the exemption is keyed on the IDENTITY `service-account-openbank-services`, and — as `balance_rest_ext.rego` records — six verified callers (settlement, transaction, account, statement, agent, billing) authenticate as that SAME service-account identity with no per-caller claim forwarded. Any holder of an `openbank-services` client-credentials token can therefore move balances (credit/debit) WITHOUT four-eyes. Bounded by: `service-balance-m2m` is that identity's only door to these actions (scoped to the action-class the verified callers need, never a blanket allow); the exemption does not WIDEN allow — it removes only the dual-control park for calls the rule already admitted; and the population shrinks as #10486 migrates callers to named per-service identities (transaction and settlement already hold dedicated ones). Precedent: the `scaChallenge.consume` exemptions (ADR-0280).

**Rollback:** set `AUTHZ_FOUR_EYES_ENFORCE=false` on the workload (or remove the env — code default `false`, ADR-0155); flagged calls execute without parking again and pending approvals expire (TTL-bounded).
## 2026-12-18 — Admin JIT elevation verified against legal-process (ADR-0406 slice 2)

An ADMIN may request and approve the release of an unbooked legal debit only while legal-process holds a live elevation for
the admin's verified token `sub`. Sandbox only: the switch is off
by default and the service refuses to start with it on unless the deployment label is exactly
`sandbox` (`AdminElevationSettings`, `@Startup`); the `admin-elevation-prod-disabled` gate makes any
change to either setting visible in review. Residual risk: it does not stop someone who deliberately
labels a production deployment `sandbox`.

| Threat | Control | Evidence |
| --- | --- | --- |
| A browser forges an elevation (header, claim or id) | `AdminElevationAugmentor` reads nothing from the request: it asks legal-process `GET /api/v1/internal/admin-elevations/live` over this service's own `legal-elevation` client (service-account-openbank-balance, over the private-CA mTLS listener), which legal-process pins by name in code and in OPA (`machine_named`), and keeps the record only if its subject equals the token `sub`. | `AdminElevationGuardTest`, `AdminElevationVerificationHttpTest`, legal-process OPA tests |
| A READ elevation writes because OPA is advisory | Startup refuses an enabled elevation unless the authorization interceptor enforces decisions. | `AdminElevationBootTest`, `AdminElevationSettingsTest`, `rest_test.rego` |
| An expired, ended or another admin's elevation is used | The augmentor drops an expired record; OPA vetoes an expired, READ-violating or machine-held elevation; every request is re-admitted by legal-process (`POST .../uses`), which re-checks live state and subject under a row lock and refuses (403) otherwise. | `AdminElevationGuardTest`, `balance_rest_ext_test.rego` |
| legal-process is down and the admin is served anyway, or served unaudited | Unreachable at verification: no elevation (an ADMIN holds no legal role, so 403). Unreachable at admission: 503 before the handler. | `AdminElevationGuardTest`, `LegalProcessElevationVerifierTest` |
| An elevated request refused by `@RolesAllowed` (requesting without the supervisor role) leaves no trace, since that check precedes the admission filter | `AdminElevationRefusalAudit` records it at legal-process from the authorization-failure event. Best effort: nothing was served, so if legal-process is down the attempt is only in this service's log. | `AdminElevationHttpIT` |
| legal-process is slow or down and takes ordinary admin work with it | **Accepted cost.** With the flag on, each ADMIN request makes one call to legal-process and an elevated one two, with short timeouts. Without an answer an ADMIN keeps their ordinary access; only a request already verified as elevated gets 503. Non-admin and machine callers never make the call. | `AdminElevationGuardTest` |
| A READ elevation is used to write, or takes away the admin's ordinary reads | OPA refuses every write under READ. An action named `.read`, `.list` or `.search` that the same person may perform without the elevated role stays allowed; other unlisted actions are refused, even if they only read; legal and protected actions never take that exception. | `balance_rest_ext_test.rego`, `rest_test.rego` |
| An elevated admin both makes and checks | Unchanged: maker ≠ checker compares the acting principal, which is the same person under any number of roles. | `LegalFundsIT` (SAME_OPERATOR) |

## 2026-12-31 — Legal debit release compares the token subject (#18908)

**S/E:** the two operators who release a permitted legal debit that never booked are compared by the
verified token `sub` as well as by username. Either match means the same person, so a username change does
not make one person two, and the next holder of a former username is refused too. A token without a `sub`
neither requests nor approves (403). **T:** V20 stores the `sub` next to each username; a CHECK refuses equal
subjects and the row guard freezes the requester's. **R:** a request recorded before V20 has no `sub` and is
not backfilled. It is not approved (409); it is requested once more, and the row keeps who asked first, who stays excluded by username.
During a rolling update, and after a rollback, a replica on the earlier version still compares usernames only.
**I:** the `sub` is in no API response, event or log. No new endpoint, role or network edge. **Residual:** two
staff accounts of one human have two subjects and count as two people; issuing one account per person stays
an identity-administration control; the verified `person_id` claim is not compared here.
A person excluded by username only, because their request was recorded without a `sub`,
is not recognised after a rename.
Evidence: `LegalFundsIT`.

## 2026-12-31: initialize opens an empty pocket only

`POST /api/v1/balances/{accountId}/initialize` now refuses a non-zero `initialAmount` or
`arrangedOverdraftLimit` with 400, for every caller. **Risk class:** integrity. A pocket's opening
state is always zero; booked funds change only through movements and the arranged overdraft limit
only through its supervisory operation. account-service, the in-repo HTTP caller, already sends
zero for both. Covered over HTTP by `BalanceInitializeFundingIT`.
