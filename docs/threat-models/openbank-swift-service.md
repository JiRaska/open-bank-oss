<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — swift-service

- **Date:** 2026-05-30
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **Money-path** bounded context (high-value wires).
- **Service ADR:** see `docs/adr/`; platform controls per ADR-0029/0030/0034.

## 1. Scope & purpose

SWIFT message handling: create, query, query-by-status, acknowledge, reject. Cross-border
high-value wire instructions — historically the highest-impact fraud target (cf. SWIFT-network
heists). Message authenticity is paramount.

## 2. Data flow (DFD)

```
[Operator/Payments] --> (REST /api/v1/swift) --> [swift-service] --> [(Postgres: swift messages)]
[Counterparty/gateway] --> (ack / reject) ----------^                    |
                                                                         +--> [(swift_outbox)] --> [Kafka swift events]
                                                                         |
                                                                         +--> [clearing-simulator] (pacs.008 out / pacs.002 in; OIDC CC; ADR-0104 D4; flag-gated; MT103→ISO20022)
                                                                         |
                                                                         +--> [account-service] (GET account standing before an MT103 release; mTLS 8443; own M2M identity; read-only)

[treasury-service] --(Kafka openbank.treasury.payments, treasury.payment.released.v1; treasury-only Write ACL)--> [swift-service]
    --> [(swift_institution_transfers + swift_outbox, one transaction per transition)]
    --> [clearing-simulator] (pacs.009 out on certis|target2|swift / pacs.002 in)
    --> (outbox) --> [Kafka openbank.swift.institution-transfers, swift.institution-transfer.status.v1] --> [treasury-service]
    refused / unprocessable release --> [Kafka openbank.dlq.swift-service.treasury-payments-in]
```

- **External entities:** operators, SWIFT gateway/counterparty (ack/reject inbound),
  clearing-simulator (SWIFT SWIFTNet proxy; swap-point for real SWIFTNet connector).
- **Trust boundaries:** SWIFT network edge (highest scrutiny); caller↔service; service↔Postgres/Kafka;
  service↔clearing-simulator (OIDC client-credentials; cluster-internal; pilot flag off by default).
- **Assets:** SWIFT MT/MX messages, BIC routing, amounts, ack/reject state.

## 3. Authn/Authz

- Send/ack/reject must be role-gated (operator/payments) + OPA enforce; inbound ack/reject must be
  authenticated to the gateway identity (mTLS allow-list).
- `send`/`ack`/`reject`/`get`/`listAll`/`listByStatus` all carry `@RolesAllowed` (2026-07-08 fix,
  see §6) in addition to the OPA `@Authorize` check. No `ROLE_SERVICE` is granted on any endpoint:
  a repo-wide sweep (issue #266, `security/swift-opa-enforce`) found no in-repo REST client or
  Kafka consumer calling `openbank-swift-service` — every endpoint is human-only today. Adding
  `ROLE_SERVICE` without a caller or a matching OPA rule would be an untested, misleading grant;
  revisit if/when a real M2M caller (e.g. a SWIFT gateway adapter) is introduced, gating the
  corresponding OPA rule on `principal.id`, not `principal.type == "SERVICE"`
  (`AuthorizeInterceptor.principalType()` never emits `SERVICE`).
- Four-eyes approval-decide endpoint: `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")`
  (the standard checker role set), plus a domain-level segregation-of-duties check (checker id !=
  maker id) — see §4a.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Forged outbound wire / spoofed inbound ack | mTLS gateway identity; message authentication; operator role |
| **S**poofing | Forged `pacs.002` ACSC from clearing-simulator (ADR-0104 D4) | clearing-simulator is cluster-internal only; OIDC CC verifies identity; `Pacs002Reader` validates XML schema before parsing; scheme accept moves message to SENT (no funds move until correspondent settlement) |
| **T**ampering | Alter amount/BIC of a message | Message integrity (signing/HMAC); immutable once submitted; audit |
| **R**epudiation | Deny sending/acking a message | AuditEvent per create/ack/reject with actor + message id |
| **I**nfo disclosure | Message content / counterparty leakage | AuthZ scoping; encryption at rest; least-privilege read |
| **D**oS | Message flooding | Rate limit; bounded queue |
| **E**oP | Unauthorized send or false ack/reject | Distinct roles; four-eyes (MakerChecker) for high-value send recommended |
| **S**poofing | A bank-own transfer injected by anything other than treasury | No REST surface creates one; the only entry is `openbank.treasury.payments`, where only the `treasury-service` KafkaUser holds Write (`kafka-treasury-mtls.yaml`; swift holds Read only, `kafka-scheme-accepted-acl.yaml`). Release (four-eyes) is treasury's control, upstream of this rail. |
| **T**ampering | Malformed or hostile release (amount, BIC, account, date, lengths) | `ReleasedPaymentValidator` refuses every rule with an ISO reason code before anything is stored or sent (`ReleasedPaymentValidatorTest`); the built pacs.009 is XSD-validated before submission and a failing one is never sent (`InstitutionTransferGatewayTest`). |
| **T**ampering | Replay / duplicate release paying twice | Natural-key idempotency: `payment_id` and `idempotency_key` UNIQUE; a replay returns the stored transfer and emits nothing; a key reused for a different payment is refused (`InstitutionTransferServiceTest`, `InstitutionTransferRailIT`). |
| **T**ampering | A lost answer turned into a second payment (timeout after the scheme took the pacs.009) | No automatic retry on the institution submission (`InstitutionTransferGatewayTest` pins its absence). The MsgId / UETR / CreDtTm are committed as SUBMITTING before the call; no readable answer moves the transfer to SUBMISSION_UNKNOWN, resolved by a status query by UETR. A status is trusted only if its OrgnlMsgId and OrgnlUETR are this transfer's; a 404 means "never received" only with the scheme's typed `UNKNOWN_UETR` body for this UETR, and then licenses ONE byte-identical resend under an optimistic version marker. A bare 404, a mismatched status, or still unknown after the resend stop in MANUAL_RECONCILIATION (a worker that loses the resend marker leaves the transfer to the winner) (metric + `SwiftInstitutionTransferManualReconciliation` alert, promtool-tested), never a resend. The simulator deduplicates on UETR (`InstitutionTransferServiceTest`, `InstitutionTransferGatewayTest`, `InstitutionTransferRailIT`, `ClearingSimulatorInstitutionTransferTest`). |
| **T**ampering | A stale replay announcing REJECTED for a payment already carried | The idempotency lookup runs before validation, so a known payment is never re-judged against today's date. Both outcomes INSERT into one claims table (`swift_institution_transfer_claims`, payment id PK, idempotency key UNIQUE) in the same transaction as their row and event; the loser writes nothing and is dead-lettered — a concurrent valid release and invalid replay yield exactly one claim and one outcome on a real Postgres (`InstitutionTransferClaimIT`, falsified by forcing the claim to always win). |
| **R**epudiation | A transition not announced, or announced without happening | Each transition commits with its outbox rows (`InstitutionTransferRailIT` asserts shared `xmin`); a refused release emits one REJECTED per payment id and is nacked to the DLQ, never acked silently. |

## 4a. Four-eyes approval (ADR-0155) — STRIDE supplement

`POST /api/v1/swift` (`swift.send`) is a money-path action; when OPA (`rest.rego`) flags it
`four_eyes_required`, `AuthorizeInterceptor` pauses the maker's call with HTTP 202 and a
`PendingApproval` id instead of invoking `SwiftResource.send()`. New endpoint `PATCH
/api/v1/swift/approvals/{id}` lets a DIFFERENT operator decide the resulting `PendingApproval`;
the maker retries `POST /api/v1/swift` with an `X-Approval-Id` header. **`authz.four-eyes.enforce`
stays `false` in this PR** — the `ApprovalStore`/endpoint are wired, but blocking is a deliberate
follow-up flip, not bundled here (see ADR-0155), matching the sepa-payment pilot (issue #413).

`swift.send` has no `@PathParam` — unlike the resource-scoped services in this rollout (e.g.
sepa-payment's `sepaPayment.transitionStatus` on `#id`), there is no message id to gate on until
after the message is created. `AuthorizeInterceptor` therefore calls
`store.create(action, resourceId = null, maker)`, so the resulting `PendingApproval.resourceId` is
always `null` — the approval binds on **action + maker only**, not action + resource + maker (see
residual risk below).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")` + OPA `@Authorize(action="swift.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own request (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer, and `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real person |
| **T**ampering | A stale, already-consumed, or unrelated `X-Approval-Id` is replayed to unlock a different send | `AuthorizeInterceptor` requires the approval's `action` + `makerId` to match the CURRENT request (there is no `resourceId` to also match here — see residual risk), `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding |
| **R**epudiation | No record of who approved a gated send | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself (Redis, TTL-bounded — see ADR-0155 Negative consequences: not yet a permanent audit trail) |
| **I**nfo disclosure | Approval id enumeration reveals action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a random UUID (`RedisApprovalStore`, not sequential) |
| **I**nfo disclosure | (issue #5679) `GET /api/v1/swift/approvals` lists every pending four-eyes request with its `makerId` and age | Role-gated `ROLE_OPERATOR`/`ROLE_ADMIN`/`ROLE_PAYMENTS` + `@Authorize(action = "swift.approval.read")`; the payload carries approval metadata only — the action name, the resource id (always `null` here, see §4a) and who asked — never message/BIC/amount details. Limit clamped to 200 — an unbounded query parameter over a Redis scan is a trivially reachable amplification. Deliberately NOT filtered to exclude the caller's own requests: hiding a maker's request from them would not stop them attempting it (the guard is in `RedisApprovalStore.decide`, server-side) and would only make the queue lie about its own depth |
| **D**oS | Flooding `POST /api/v1/swift` to exhaust Redis with pending approvals | Bounded by the same rate-limit/idempotency controls as the gated endpoint itself; each `PendingApproval` is TTL-bounded (86400s) so abandoned records expire |

**DFD update:** adds `Operator (checker) → GET /api/v1/swift/approvals → Redis (approval:*)` and
`Operator (checker) → PATCH /api/v1/swift/approvals/{id} → Redis (approval:*)` alongside the
existing `POST /api/v1/swift` edge; the maker's retry reuses the existing DFD edge.
**Risk class:** integrity (segregation of duties) + confidentiality (approval record scope).
**Rollback:** `authz.four-eyes.enforce=false` (default) — the endpoint and store exist but do
not change any existing request's outcome until explicitly flipped.

## 5. Residual risks / assumptions

- **Four-eyes for high-value sends** strongly recommended (ADR-0034 MakerChecker).
- Message-level authenticity (signing) is the dominant control against wire fraud.
- Sanctions screening: MT103 debtor and beneficiary are screened in-service before release (2026-11-14 entry). MT202 institution transfers (bank-to-bank, BICs only) are not name-screened by this rail; treasury release is their control.
- **`swift.send`'s `PendingApproval` has no `resourceId` binding** (action + maker only, per §4a) —
  unlike the resource-scoped services in the ADR-0155 rollout (e.g. sepa-payment), a checker cannot
  distinguish between two concurrently-pending sends from the same maker by looking at the approval
  alone; the approval id itself (opaque, out-of-band, e.g. via the request/notification the checker
  reviews) is the only disambiguator. Acceptable for the pilot rollout but worth revisiting if a
  maker can have multiple simultaneous pending sends in practice.
- **Four-eyes `PendingApproval` records are TTL-bounded (Redis), not a permanent audit
  trail** (ADR-0155) — a durable-audit requirement for "who approved what, forever" would
  need an additional store; not implemented in this PR.
- **`SwiftResource` now has `@RolesAllowed` on every method** (`send`, `ack`, `reject`, reads) —
  closed by PR #568/#571 (2026-07-08, see §6), landed separately from and just ahead of this
  ADR-0155 wiring. The new `ApprovalResource.decide` endpoint added here is role-gated the same
  way (`@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")`, see §3/§4a).

## 6. Change log

- **2026-10-24** — **No `PmtTpInf` on the cover pacs.008, by decision (#13663).** `openbank-libs-iso20022` gained an optional payment-type block; `SchemeGatewayAdapter` passes `paymentTypeInformation = null` explicitly, because a cross-border cover payment is not a SEPA scheme transfer and must not claim the EPC service level `SEPA`. The emitted XML is byte-identical to before (pinned by the library golden test). No behaviour change.

- **2026-10-19** — **Bank-own (financial-institution) transfer rail (contract 9.3).** swift-service consumes `treasury.payment.released.v1` from `openbank.treasury.payments` (KafkaUser Read + group `openbank-swift-service`; only treasury holds Write), validates it strictly, stores it in `swift_institution_transfers` (V13, natural-key unique), builds an XSD-valid ISO 20022 pacs.009.001.08 (CORE) plus an MT202 rendering, submits it on the CERTIS / TARGET2 / SWIFT route of the clearing simulator through `SchemeGatewayPort`, and publishes `swift.institution-transfer.status.v1` (ACCEPTED / SENT / SETTLED / REJECTED) through its outbox to `openbank.swift.institution-transfers`. **New trust boundary:** an asynchronous inbound money instruction. Controls are in §4 (treasury-only write ACL, strict validation, natural-key idempotency, atomic outbox, DLQ `openbank.dlq.swift-service.treasury-payments-in` with explicit nested config). **No new REST write surface.** Submission is single-shot with SUBMITTING/SUBMISSION_UNKNOWN resolved by UETR status query (no blind resend). A resolution sweeper (`InstitutionTransferResolutionSweeper`, suspend `@Scheduled`, bounded batch, per-item isolation, outcome metrics, liveness heartbeat) queries unknown submissions and SENT transfers past a minimum age by UETR: ACSC settles a SENT (ACSP) transfer announcing SETTLED only, RJCT rejects it, and an ambiguous answer or a SENT transfer unknown to the scheme stops in MANUAL_RECONCILIATION. Concurrent movers lose on the transfer's optimistic version (`InstitutionTransferServiceTest`, real cron in `InstitutionTransferSweeperIT`). Rollback: revert; V13 tables are dropped by a follow-up migration.

- **2026-10-17** — **Value date fixed: `TransactionServiceClient` is now GENERATED from transaction-service's `openapi.yaml` (ADR-0319).** The hand-written interface and DTOs were replaced by a sub-interface of the client built in `openbank-client-transaction`; the MT103 value date, which the service holds as `YYYYMMDD`, is now converted to an ISO date before sending - the previous raw value could not be parsed by transaction-service (`LocalDate.parse`), so the settlement booking could never have been accepted. **This turns the MT103 settlement booking ON for the first time: it is a money-movement change and waits for the owner's decision before it is merged.** Only HTTP 200/201/202 with a readable `COMPLETED` transaction proves settlement. Missing/unreadable or FAILED/in-progress responses remain uncertain; 409, 400/422 and 204 do not complete the message. The caller retains SENT after an unavailable/uncertain result; no automatic SENT redriver is implemented here. Any later reconciliation must reuse the original idempotency key; an unparseable stored value date sends nothing. **STRIDE-T/S (trust boundary):** the outbound call is the same route, the same NAMED oidc-client `m2m` (Keycloak client `openbank-swift`) and the same `SyntheticTaintClientFilter` registration, pinned by the existing `M2mOidcClientIdentityWiringTest`-style wiring assertions and by the consumer pact (literal `/api/v1/transactions`, replayed by transaction-service's `@PactFolder` class). What changes is where the request/response types come from: the provider's own spec, so a spec change now fails this service's compile instead of production, and the request carries the spec's full optional field set serialised as `null` (transaction-service ignores them). No new credential, no new scope, no new network path. Rollback: revert the commit (the hand-written client returns).
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `swift_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; as a kernel (ADR-0327) repository it is covered with no change of its own. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-27** — `ApprovalResource`'s body (limit clamping, null-body 400, unknown-id 404,
  checker id resolution from `SecurityIdentity`, self-approval propagation, wire DTOs) now
  delegates to shared `com.openbank.libs.approval.web.ApprovalEndpointSupport` (libs-runtime,
  issue #10915/#11031). Paths, `@RolesAllowed`/`@Authorize` values, status codes, JSON field
  names and `openapi.yaml` are unchanged; `swift.send`'s lack of a `@PathParam` still means
  `PendingApproval.resourceId` is always `null` for this service. Only the
  `@Path`/`@RolesAllowed`/`@Authorize`/`@Tag` annotations remain per-service, and
  `checkerId(identity)` is resolved AFTER the null-body check (same ordering `decide` documents in
  libs-runtime, fixed in #11033/#11047).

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

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal clearing and transaction REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or payment-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-05-30** — Added `swift_outbox_seq` (Hibernate fix). Additive DDL only — no new flow/surface/
  boundary. Risk class = **availability**, mitigated by the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`).
  Rollback: `DROP SEQUENCE`.
- **2026-06-23** — ADR-0104 D4: real ISO 20022 `pacs.008` submission to SWIFT SWIFTNet via
  `clearing-simulator`. New outbound trust boundary: `swift-service → clearing-simulator`
  (POST `/api/v1/clearing/credit-transfers`, pacs.008 XML; pacs.002 XML response; OIDC CC).
  MT103 fields (sender/receiver BIC, value date, amount, beneficiary account, charge code) are
  converted to a `CreditTransferInstruction` and the resulting pacs.008 XML is persisted as
  `rawMt` on the `SwiftMessage` for audit tracing. **Flag-gated**
  (`openbank.swift.scheme-submission.enabled`, off by default; only MT103 messages eligible). Fails
  **closed**: gateway unreachable → message stays VALIDATED. `ACSC` → SENT (rawMt populated),
  `RJCT` → REJECTED. **New STRIDE row**: forged `pacs.002` ACSC → mitigated by cluster-internal
  isolation, OIDC CC, schema validation. **Risk class = integrity** (scheme verdict gates
  high-value wire state) and **confidentiality** (BIC, amount, account sent to simulator; mitigated
  by OIDC CC + cluster-only ingress). **DFD update**: added `clearing-simulator` edge (see §2).
  Added `quarkus-oidc-client-reactive-filter` + `quarkus-rest-client-reactive` deps to
  `build.gradle.kts`. No DB schema change; rollback = flag OFF.
- **2026-07-08** — Fixed **E**oP gap found during the issue #413 four-eyes audit: `POST
  /api/v1/swift` (`send`, action `swift.send`) had no `@RolesAllowed` at all — this section
  already documented "role-gated (operator/payments)" as a control, but it was never wired on
  the endpoint, so any caller clearing the OPA `@Authorize` check could initiate an outbound
  wire regardless of role. Added `@RolesAllowed(Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)` to
  `send`, matching the `create` convention on sibling money-path payment services
  (domestic-payment, sepa-payment). No DFD/schema change; rollback = revert the annotation.
  same resource are also missing `@RolesAllowed` and rely on OPA alone (PR #568).
- **2026-07-08** — Follow-up to the `send` **E**oP fix (PR #568, same day): `ack`, `reject`, `get`,
  `listAll`, `listByStatus` on `SwiftResource` also had no `@RolesAllowed` and relied on OPA
  `@Authorize` alone. Added `@RolesAllowed(Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)` to the
  mutating `ack`/`reject` endpoints (matching `send`'s role set and the OPA `operator-swift-write`
  rule's operator/admin gate) and `@RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.PAYMENTS,
  Roles.ADMIN)` to the read/list endpoints (`get`, `listAll`, `listByStatus`), matching the
  `getPayment`/`listPayments` convention on `DomesticPaymentResource`/`SepaPaymentResource` minus
  `ROLE_SERVICE` — investigated and deliberately omitted (see §3): no in-repo caller of any
  SWIFT endpoint exists yet, human-only per the OPA policy landed the day before
  (`security/swift-opa-enforce`, issue #266). No DFD/schema change; rollback = revert the
  annotations. Also updated `SwiftResourceAuthzTest`'s anonymous-access assertion (404 -> 401)
  to match the new `@RolesAllowed` outer gate.
- **2026-07-08** — ADR-0155 four-eyes enforcement rollout (issue #413), mirroring the
  sepa-payment pilot. New endpoint `PATCH /api/v1/swift/approvals/{id}` + ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`)
  (Redis-backed `ApprovalStore`) + `AuthorizeInterceptor` four-eyes gate (openbank-libs-runtime,
  shared, opt-in) on `swift.send`. New STRIDE supplement §4a; new residual risk noting
  `swift.send`'s `PendingApproval` has no `resourceId` binding (action-scoped only, no path
  param on `send`). The `@RolesAllowed` gap on `ack`/`reject`/`get`/`listAll`/`listByStatus` noted
  as open in earlier drafts of this entry was closed by the two entries above (PR #568/#571,
  landed just ahead of this one) before merge. `authz.four-eyes.enforce` defaults `false` — no
  behavior change to any existing request in this PR; flipping it is a tracked follow-up. No DB
  schema change (Redis, TTL-bounded); rollback = revert the commit (or leave
  `authz.four-eyes.enforce=false`, its default).
- **2026-08-19** — `ApprovalResource` served only `PATCH /{id}` (decide), so a `swift.send`
  four-eyes decision parked at 202 was discoverable only by whoever had been handed its approval
  id out of band — the ceremony completed only if the two operators were already talking, and the
  24h Redis TTL then expired the request silently otherwise (issue #5679, mirroring sanctions
  #3472, ledger, domestic-payment and sepa-instant). Added `GET /api/v1/swift/approvals` (§4a new
  I row); additive-only OpenAPI change (1.2.0 -> 1.3.0, ADR-0048).
  - **Checked the existing decide endpoint's own authz posture while here** (verify-by-effect, not
    by appearance): `opa eval` against the real `rest.rego` + `swift_rest_ext.rego` +
    `rules-opa-data.yaml` bundle showed `swift.approval.decide` resolving **`allow=false` for a
    real ROLE_OPERATOR** — the action was entirely absent from `rules.yaml`'s
    `role_action_matrix` (present for the sibling `sepaPayment.approval.decide`, absent for this
    service's own decide action since the four-eyes gate was wired on 2026-07-08) and
    `swift_rest_ext.rego`'s own `operator-swift-write` rule only ever covers `send`/`acknowledge`/
    `reject`, never `approval.decide`. The decide endpoint has therefore been 403ing every
    operator in any `AUTHZ_ENFORCE=true` environment since it shipped — same shape as the
    balance-service gap found by #5686/#5690 and the sepa-instant gap found by #5694. **Fixed** by
    adding the matrix grant (mirroring `sepaPayment.approval.decide`'s entry) to both
    `role_action_matrix.ROLE_OPERATOR` and `shared_m2m_matrix_write_grants.declared`, then
    regenerating `rules-opa-data.yaml` and every service's OPA bundle (a `role_action_matrix` edit
    restamps the fleet). Verified with `opa eval` (loaded so `data.rules.*` actually resolves —
    the bundle's own `rules/data.yaml` layout, not a bare directory named `rules`, which silently
    drops the prefix and would have made the "before" reading a false positive too):
    `swift.approval.decide` now resolves `allow=true`/`reason=matrix-allows` for ROLE_OPERATOR,
    and a non-operator role (`ROLE_KYC_OPENER`) still resolves `allow=false`. The new `GET`
    (`swift.approval.read`) needed no matrix entry — `operator-read-any` in base `rest.rego`
    already grants any `ROLE_OPERATOR`/`ROLE_ADMIN` action ending in `.read`, confirmed the same
    way.
  - **Known residual, not fixed here**: `matrix-allows` is role-only, and the deployed realm
    template gives `service-account-openbank-edge` `ROLE_OPERATOR` in at least one environment
    (see root `CLAUDE.md`'s realm-drift note) — the same exposure balance-service closed with a
    per-service `prohibited` rule in `balance_rest_ext.rego`. `swift_rest_ext.rego`'s own header
    already documents that a repo-wide sweep found no in-repo REST client or Kafka consumer
    calling `openbank-swift-service` at all today, so there is no verified in-repo M2M caller to
    scope a prohibition against; `rules.yaml`'s `shared_m2m_write_prohibition.deferred` already
    lists `operator-swift-write: "no identity-scoped rule; callers unverified"` for the same
    reason. Building a new prohibition mechanism was out of scope for this PR's mirrored fix;
    tracked as follow-up under issue #5679's own money-path-first ordering.
  - **Rollback:** revert both commits independently — the matrix grant only changes an OPA
    `allow` decision (advisory in this environment, `authz.four-eyes.enforce=false`), and the new
    `GET` is additive.

- **2026-09-28** — **`ApprovalEndpointSupport.decide()` now resolves the checker identity lazily,
  after the null-body check (#11047/#11061).** The prior parameter was a bare `SecurityIdentity`,
  which looked like it deferred `checkerId()` resolution past `requireNotNull(request)` but did
  not: Kotlin evaluates a call's argument expressions before the function body runs, so passing a
  caller's `lateinit var identity` as that argument threw UninitializedPropertyAccessException at
  the call site whenever the body was null — before `decide()` ever reached its own null-body
  guard, inverting the documented and tested "null body rejected before any identity is resolved"
  contract (`ApprovalNullBodyTest`, #3029). `decide()` now takes an
  `identityProvider: () -> SecurityIdentity` supplier; this service's call site (stranded on the
  older `support.decide(id, request, identity)` form by #11079 merging just ahead of this fix) is
  migrated to `support.decide(id, request) { identity }`, and the supplier is invoked only after
  `requireNotNull(request)` returns. **Risk class:** none — fixes an incorrect 500
  (uninitialized-property crash) on a malformed request back to the intended 400; no endpoint,
  authorization, self-approval or wire-shape change. Rollback: revert to the eager
  `SecurityIdentity` parameter.
- **2026-09-21** — **Own machine identity for the MT103 settlement booking (#10486 batch 2).** `TransactionServiceClient` now mints its bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-swift` (`ROLE_API` only); transaction-service grants it exactly `transaction.create` (`service-swift-transaction-create`). **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/swift-service` (`client_secret`), projected by the `swift-service-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-10-03** — Outbox moved onto the kernel outbox v2 repository (ADR-0327 phase 3 pilot,
  #11652): `SwiftOutboxRepositoryImpl` extends `AbstractPanacheOutboxRepository`, which claims by
  aggregate head (per-aggregate event order now holds under any replica count, including the
  canary window), parks a failed head behind `next_attempt_at` backoff, and batches `markSent`.
  `V10__outbox_v2.sql` is additive only (`next_attempt_at` column + two partial indexes,
  `IF NOT EXISTS`). No new flow, surface, principal or data class: the outbox write still joins
  `SwiftRepository.saveWithOutbox`'s single `Panache.withTransaction` (T on the message/event
  pair unchanged — `SwiftOutboxAtomicityIT`'s same-`xmin` proof still applies), and the publish
  bulkhead widens from 1 to `OutboxDispatch.SEND_CONCURRENCY` (D), bounded per batch.
- **2026-10-03** — **Kernel Money at the submit boundary (#11604).** `POST /api/v1/swift` now builds
  a kernel `Money` from `amountMinorUnits` + `currency` (`Money.parseInbound`) in `SwiftResource`,
  before `SwiftService.send` looks up the `idempotencyKey`. **Tampering / input validation:** a
  currency that is not ISO 4217 with a minor unit (any string was accepted, stored and sent to the
  scheme gateway before) answers **400 `CURRENCY_UNSUPPORTED`**; a fractional `amountMinorUnits`
  (silently truncated by Jackson's float-to-int coercion before) answers **400
  `AMOUNT_SCALE_EXCEEDED`**; a value beyond a signed 64-bit integer answers **400
  `VALIDATION_ERROR`** — rendered by libs-runtime `InvalidMoneyExceptionMapper`, field named, value
  never echoed, no row, no outbox event, no downstream call, key not consumed
  (`SwiftMoneyBoundaryIT`). Deliberately **no currency allow-list**: SWIFT is cross-border, so JPY
  (0dp) and KWD/BHD (3dp) are valid. **Integrity of the amount on every outbound edge:** the pacs.008
  `IntrBkSttlmAmt`, the transaction-service settlement `amount`, the `swift.message.status-changed`
  event `amount` and the `/messages` list `amount` now come from the `Money` at the currency's own
  minor unit; all four used a fixed two-place shift, so 1000 JPY minor units went out as `10.00`
  JPY and 1500 KWD as `15.00`. Every two-decimal currency is byte-identical. The DB keeps
  `amount_minor_units BIGINT` + `currency CHAR(3)` unchanged; sandbox data checked read-only before
  the change: 6 rows, all `EUR` (5000–12345 minor units), so no stored row reads differently. The
  `GET`/`POST` response shape is held by a `SwiftMessageView` mirroring the former domain members.
  No new endpoint, caller, privilege or event. Rollback: revert the commit.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-22** — **Settlement answer bound to the request (#13217).** `SettlementAdapter` settles an MT103 only on HTTP 201 with a COMPLETED transaction (enforced by the shared facade) that has an id and matches the request's type, source account, amount, currency, rail and instruction type. HTTP 200/202 and a COMPLETED booking for something else no longer mark the message settled; it stays SENT. **Tampering / repudiation:** a wrong or foreign booking can no longer be recorded as this message's settlement. Same edge, identity, credential and endpoint; no new event. The consumer pact pins the bound response fields so the provider replay keeps them honest. Rollback: revert the commit.

- **Outbound local booking proof (#13623).** Internal nullable due/proof/transaction columns
  retain unresolved obligations across independent ACK/reject status changes. Narrow row-locked,
  version-checked writes commit accepted-due/SENT/event and proven-booking/COMPLETED/event
  atomically. Network calls hold no database lock. Existing strict provider binding and booking
  key remain unchanged; callbacks win over stale completion. Pending local proof is not evidence
  that the provider did not book. Coverage of historical rows is explicitly unknown rather than
  backfilled from creation. Fixed-rail gauges expose tracked age and unknown coverage separately;
  no payment identities or private errors enter labels. No new endpoint, caller privilege,
  financial retry, SLA or alert. Rollback readers/writers while retaining additive metadata;
  reconcile/export obligations before any destructive schema removal.

- **2026-10-23** — **Unsettled-booking alert (#13623).** `SwiftBookingUnsettled` pages when the oldest open MT103 booking clock passes 30 minutes; runbook `docs/runbooks/0032-payment-rail-unsettled-booking.md` (SWIFT section). **Threats addressed:** *denial of service / silent loss.* A message the scheme accepted whose debit never booked used to sit in SENT with one WARN line. swift-service makes a single transaction-service call with no retry, so every non-booking was permanent and invisible. It now pages, including the two holds the outcome counter never sees: no ordering account id, and an unparseable value date. A cold pod reads NaN and never fires; a stopped sweep is caught by `WorkflowLivenessStale` (`swift-booking-age`). *Information disclosure:* the alert carries `rail`/`service`/`severity` labels only. *Repudiation:* the runbook forbids using `ack`/`reject` to silence it. They do not touch the booking clock, and a REJECTED status on a scheme-accepted message would misstate the record. **Residual:** there is no re-drive (#13686), so a transport failure on the only call can be resolved only by a finance correction plus an Alertmanager silence with a ticket. No code, authorization, endpoint or retry change in this service. Rollback: revert the rule.

- **2026-10-23** — **Settlement re-drive (#13686).** `SwiftSettlementRedriveScheduler` (suspend `@Scheduled`, every 60 s) re-settles an MT103 that is `SENT` with an open booking clock (`booking_first_due_at` set, `booking_proven_at` null), never on `SENT` alone, through `SwiftService.settleAccepted`. **Threats addressed:** *denial of service / silent loss.* A transport failure on the only transaction-service call used to leave the ordering customer's debit unbooked for good; it is now retried with bounded backoff (2m doubling to 1h, 10 attempts), and an exhausted message is counted (`openbank_payment_unsettled_total{outcome="redrive-exhausted"}`) while its open clock keeps `SwiftBookingUnsettled` firing. *Tampering / double booking:* the re-drive never calls the scheme, reuses the `swift-settlement-<messageId>` key, and rebuilds the request from the stored message, so the value date is the MT103's 32A date and the body equals the first attempt's. Three independent guards: a durable claim (token + 2m lease, one conditional UPDATE, every later write conditional on the token) lets one caller per message call transaction-service; the idempotency key makes a second landing a replay; the locked completion write allows one proof and one COMPLETED event. `SwiftSettlementRedriveIT` runs two concurrent re-drives against PostgreSQL and asserts one call, one proof and one COMPLETED event; removing the claim's lease predicate makes it fail. *Elevation of privilege:* no new endpoint or caller; the runbook's re-arm of an exhausted message is a DB write to bookkeeping columns only, which may not touch the proof columns. *Information disclosure:* no new metric labels beyond the bounded `outcome` value. *Double debit by a racing manual remedy:* the alert fires at 30m while the re-drive may still be live for hours, so the runbook's first SWIFT step is a four-eyes stop (`booking_redrive_stopped_at` + reason with ticket, approver and executor) that is refused while a live claim exists and that the claim SQL honours; `ack`/`reject` stop it too and answer 409 during a live claim. `SwiftSettlementRedriveSweepIT` drives the real cron and asserts no call for a stopped message. Unparseable stored data is `bad-data` and exhausts at once; a per-message database error is counted (`redrive-error`) without aborting the batch. *Stalled lease:* a re-drive stalled past its lease can let a stop succeed while its call is in flight. The completion is deliberately not conditional on the claim (a booking made must never lose its proof); losing the claim is counted as `late-completion`, and the runbook requires any manual booking to use the same `swift-settlement-<messageId>` key and to read transaction-service for it after the stop, so dedup makes a second debit impossible. The operator stop commits in its own transaction before the status write; that fails safe (a stopped message the sweep never books, alert still firing). *No booking owed:* a four-eyes runbook-only waive (`booking_waived_at`, reason, approver; never written by the service, read-only on the entity) removes a message from the age gauge, the alert and the sweep. **Residual:** the booking clock is not closed by `ack`/`reject` (it closes only on a proven booking, so the alert keeps naming the unbooked debit); a stored `FAILED` or mismatched answer still exhausts and needs the runbook's reconcile or reverse; an acknowledged or rejected message is not re-driven. Rollback: `SWIFT_SETTLEMENT_REDRIVE_ENABLED=false`; the V12 columns are additive and inert without the sweep.


- **2026-10-23 — Nullable destination binding (#13217).** The outbound SWIFT booking
  has no internal `targetAccountId`. A completed response must preserve that expected null;
  an otherwise matching transaction naming an internal destination is rejected and counted as
  a mismatch, without confirming settlement. The existing type, source account, amount, currency,
  rail, instruction type, completion and transaction-id checks remain in force. Same identity,
  endpoint and idempotency key; no retry, API or schema change. Rollback: revert this predicate
  change; the prior acceptance of an unexpected destination returns.

- **2026-10-23 — Late booking proof (#13686/#13217).** After a stalled re-drive, an operator ACK/REJECT may already have committed. A separate short row-locked internal write retains strictly validated provider proof only for the unchanged original request and a durable operator stop. It preserves the operator status and metadata, emits no invented COMPLETED transition, replays the same transaction id without another write, and refuses conflicting proof. Normal completion CAS remains strict. Waiver evidence requires a complete non-null, nonblank triple; SQL NULL cannot silently exclude an obligation. No new endpoint, retry key or scheme submission.

### Institution-transfer response, lifecycle and log boundaries (#13838)

The existing outbound pacs.009 trust boundary binds a pacs.002 submission result to the stored message ID and UETR before treating it as a scheme decision. Missing or different identity is an unavailable answer; reconciliation retains the original transfer identity. A timeout may record uncertainty only for the sending `SUBMITTING` version. A newer lifecycle decision or resend claim is preserved, including when the expected-version write loses a race. These controls preserve the existing submission identity and idempotency contract; they add no caller, credential, permission, endpoint or retry budget.

Operational logs retain failure classification and trusted stored transfer identifiers without raw dependency exception chains or XML validation diagnostics. The consumer's retry helper uses a redacted exception view and a canonical UUID key (or no key), while classification, attempts and the final nack receive the original failure. Gateway, lifecycle, consumer and Pact regressions verify the response binding, concurrent-state preservation and observable logging boundary. This is source-level control evidence, not a claim of deployed service or successful rollout. Rollback reverts the application changes while retaining existing transfer rows and schema; it must preserve the stored submission identity and payment lifecycle records.

- **2026-11-01 — Shared unsettled-outcome vocabulary (#13669).** The five shared `outcome` label values of `openbank_payment_unsettled_total` (`mismatch`, `failed-replay`, `conflict`, `unexpected-status`, `transport-error`) now come from one `UnsettledOutcome` type in `openbank-client-transaction` instead of a per-service copy; SWIFT keeps its four re-drive/stored-data values as a separate extension type that cannot redefine the shared ones. **Threats addressed:** *repudiation / silent loss of alerting* — two copies of a closed label set could drift, renaming a series an alert selects on so the alert reads zero while bookings fail; one definition removes that drift path. Wire values are byte-identical, pinned by literal-label tests in the client module and the service. No behaviour, endpoint, permission, retry or data change; no new labels and no payment identities in labels. Rollback: revert the refactor; the series names do not change either way.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-14 - Sanctions screening before MT103 release (ADR-0032)

Before this change no code in swift-service screened anyone, and the compliance doc's "expected
UPSTREAM" was not true: transaction-service, the only upstream, screens nothing either. So an MT103
reached the scheme gateway with neither the ordering customer nor the beneficiary checked against
the sanctions lists.

`SwiftSanctionsScreening` now runs before `SchemeGatewayPort.submit`. It screens the ordering
customer (DEBTOR, when named) and the beneficiary (CREDITOR) through sanctions-service
(`POST /api/v1/sanctions/screen`) and decides with the shared `libs-fincrime` `ScreeningPolicy`,
the same rule sepa-payment, domestic-payment and fx-service use.

- **BLOCK** (HIT, ESCALATED, or POTENTIAL_HIT above 0.85): the message goes to `REJECTED` with
  `rejectionReason = SANCTIONS_HIT`, the status-change event is written to the outbox in the same
  transaction, and a CRITICAL AML case is opened.
- **REVIEW** (POTENTIAL_HIT at or below 0.85): the message stays `VALIDATED` (never released) and a
  HIGH case is opened for a human.
- **Blank debtor or beneficiary name**: held in `VALIDATED` with a MEDIUM `PARTY_UNSCREENABLE` case. A blank free-text name never means "skip that side". Residual: the debtor name is the request's free-text field and is not read from the party record for `orderingCustomerAccountId`. swift has no party client yet, so that is a follow-up.
- **sanctions-service unreachable** (after retry, timeout and circuit breaker): fails closed. The
  message stays `VALIDATED` and a MEDIUM `SCREENING_UNAVAILABLE` case is opened. An unknown or
  missing status parses as ESCALATED, which blocks.
- **Screening flagged as incomplete** (`truncated`, #15724): the message stays `VALIDATED` with a HIGH
  case for a person. A BLOCK stays a BLOCK.

**STRIDE**
- **Tampering / elevation:** a sanctioned beneficiary can no longer be paid by sending MT103 to this
  rail directly. That was the gap.
- **DoS:** a sanctions-service outage now stops MT103 releases. That is the intended trade (fail
  closed). Held messages stay `VALIDATED` and are visible to operators. Nothing re-submits them
  automatically.
- **Spoofing:** swift-service is a new caller of aml-service `amlCase.create`, as its own machine
  principal `service-account-openbank-swift` (named oidc-client `m2m`, ROLE_API only). The
  aml-service rego (`service-aml-case-create-m2m`) and the in-service guard
  (`AML_CASE_CREATE_MOVEMENT_SERVICES`) both name it. It gets no other aml verb. The mTLS client
  certificate is `swift-service-internal-tls` (private CA, mounted at `/mnt/aml-tls`). The sanctions
  screen needs no new grant: base `rest.rego` already allows `sanctions.create` for service accounts.
- **Repudiation:** the AML case carries the swift message id as `transactionId`. swift has no
  account-service client, so `partyId` carries the ordering customer's account id. That is the same
  compromise sepa-payment documents for a failed party lookup (#8505). If a message has no
  `orderingCustomerAccountId`, no case can be opened. The verdict still applies and the gap is logged
  at ERROR (`aml.case.not_opened`).
- **Information disclosure:** names go to sanctions-service, which already receives them from the
  other rails. No new data class leaves the namespace.

**Residual:** MT202 institution transfers (treasury release, BICs only) are not name-screened here.
Held messages need an operator to act. Rollback: revert the commit. MT103 then releases unscreened
again, so roll back only together with a compensating hold.

## 2026-11-18 - Released-payment IBANs validated by the shared Iban validator (#16748)

`ReleasedPaymentValidator.isAccount` carried its own mod-97 copy. It now calls
`com.openbank.libs.domain.account.Iban.isValid`, which also checks the SWIFT registry length per
country and the 02..98 check-digit range. **Tampering:** a treasury release naming an IBAN that
passes a bare mod-97 but cannot exist (wrong length for its country, unknown country) is now refused at
intake instead of reaching an MT202. No new caller, grant or data class. Test:
`ReleasedPaymentValidatorTest` (impossible-for-country IBAN refused, registry-length boundary
accepted; red on the old copy). Rollback: revert; the rail returns to the weaker local check.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.


## 2026-12-10 — ADR-0355 candidate worker recovery

A Ready candidate pod with no server-side workflow or activity poller is unavailable for payment execution. A reviewed pod-template recovery annotation creates a replacement candidate process with the same immutable image digest and build identity. It changes no selector, endpoint, credential, network edge, schema, routing, dispatch or API Rollout state, and leaves the legacy worker untouched. Acceptance requires both candidate pollers before any separately authorized ramp; otherwise routing remains unchanged. Residual risk: the SDK reconnect root cause remains unconfirmed, so replacement is bounded recovery rather than a claimed permanent reconnect fix.

## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For swift-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied payment-rail references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-22 — One scheme submission per MT103 (#19437)

- **Tampering:** an MT103 could reach the scheme twice. The gateway client retried after its timeout, and a failed write after acceptance left the row `VALIDATED` with no record that the message had left. The service now commits `scheme_dispatched_at` before the call. A message that may have been sent stays `VALIDATED` and is not submitted again. The claim is cleared only when the failure proves nothing left the process.
- **Elevation of privilege:** no new caller, endpoint, credential or role. `GET` now returns `schemeDispatchedAt` so an operator can see the hold.
- **Residual risk:** if the process stops after the scheme accepted the message and before the status write, the answer is lost. The message stays held until an operator reconciles it with the scheme record.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

## 2026-12-24 — Debtor standing before an MT103 release (#15724, ADR-0374)

New outbound edge: swift-service reads one account at account-service over mTLS as
`service-account-openbank-swift`. No new inbound edge, secret, role or Kafka topic.

- **Tampering:** an MT103 is claimed for the scheme only after an explicit answer that the ordering customer's account is ACTIVE and may be debited. Any other answer, including an error, an unknown account and a contradictory response, sends nothing. An MT103 must name the account it debits.
- **Repudiation:** a rejection and its status event commit in one transaction. The rejection is one conditional update that applies only while the message is `VALIDATED` and unclaimed, so a message that may have been sent is never recorded as refused. An operator's acknowledgement or rejection is conditional in the same way: under a row lock it applies only while the status is the one the operator saw and no scheme claim is open.
- **Spoofing:** a 404 is read as an unknown account only with the code `ACCOUNT_NOT_FOUND`. A 404 from a wrong route or a proxy is no answer: the message waits and is checked again.
- **Information disclosure:** every refusal has one fixed reason, so it does not reveal a restriction or an unknown account. Exhausted retries have a separate technical reason, which says nothing about the account. Logs and metric labels carry no account id and no restriction detail.
- **Denial of service:** without account-service no MT103 is released. Messages wait `VALIDATED`, are checked at most three more times within about 7 minutes and are then rejected unsent. A message older than 15 minutes is rejected without another check, so a stopped sweep leaves none open once it runs again. A message is stored together with its first retry time, so a crash cannot leave it outside the schedule. `SwiftDebtorStandingUnavailable` and `SwiftDebtorStandingExhausted` report it.
- **Elevation of privilege:** account-service's policy grants this identity `account.read` and no other account action. Policy tests cover the grant and the denials.
- **Unsent submission:** the claim is cleared only when the failure proves that nothing was sent, in one write with the next retry time. The message is then submitted again within the same bounded retry or rejected. Any other failure keeps the claim.
- **Held message:** an MT103 that may have been sent has no automatic end. `SwiftMessageDispatchHeld` reports it after 15 minutes. It is resolved by two people with evidence from the scheme (next entry).
- **Residual risk:** the account can change between the answer and the submission. The check is the last step before the claim, so the window is one database write and the start of the scheme call. Settlement booking does not repeat the check, because a sent message must be booked.
- **Evidence:** `SwiftDebtorStandingRetryIT`, `AccountStandingAdapterTest`, `AccountStandingPactConsumerTest`.

Bank-own transfers (pacs.009) debit no customer account and do not use this check.

## 2026-12-24 — Customer notice after a rejection (#15724)

New producer edge: swift-service writes notification requests to `openbank.notification.requests`. No new
inbound edge, secret or role.

- **Spoofing:** `X-Customer-Party-Id` is used only when the verified token belongs to customer-edge's own service account. From any other caller it is ignored, so nobody else can choose who is notified.
- **Tampering:** the party id is written once with the message and never updated.
- **Repudiation:** the rejection, its event and the notice request commit in one transaction. A rejection that did not apply writes none of them.
- **Information disclosure:** the notice carries the amount, the currency and one neutral text. The party id is not in API answers, status events, logs or metric labels.
- **Rollout:** a notice row is written only with `openbank.swift.customer-notice.enabled`, which is off by default. It is turned on after the rollout is complete, and turned off and drained before a rollback (05-operations).
- **Denial of service:** the rejection does not wait for Kafka. A notice that cannot be published is retried and then reported by `SwiftOutboxDeadLettered`.
- **Residual risk:** screening rejections and an operator's own rejection send no notice, as on the domestic rail. A scheme refusal recorded by two people does.
- **Evidence:** `CustomerRejectionNoticeTest`, `SwiftCustomerNoticeIT`, `SwiftCustomerNoticeOffIT`.

## 2026-12-24 — Resolving held MT103 messages (#15724)

New inbound: three operator endpoints under `/api/v1/swift/{id}/dispatch-resolutions` and the topic `openbank.aml.events`. New outbound call: `transaction.search` at transaction-service, over the existing mTLS edge and identity. New tables `swift_screening_cases` and `swift_dispatch_resolutions`. No new secret or role.

- **Elevation of privilege:** one person cannot book, resubmit or reject a held message. The service refuses the proposer as the decider and a table constraint does the same. It also refuses the person who created the message. Both rules compare the account and the person id (token claim `person_id`), so two accounts of one person do not count as two people. A missing person id of the proposer, the decider or the creator is refused, and the decider needs a second factor. The policy grants both actions to `ROLE_OPERATOR` and `ROLE_ADMIN` and to no machine; the service refuses a machine as well, so this holds while the policy is advisory. Policy tests cover the grants and the denials.
- **Tampering, second debit:** SENT and NOT_SENT, which both end in a booking, are refused while the ordering account has a debit since the creation of the message with the same amount or a reference of the payment, and while the list of debits is not known to be complete, and once the booking is proven, waived or handled by hand. The booking runs under the usual key of the message. The decider can name a found debit as another payment, with a reason that is stored; a debit that carries the message id cannot be named. A decision applies only while the message carries the submission the answer is about, under a row lock.
- **Tampering, screening:** a decision counts only with the key of a stored hold and the origin of the held-payment intake, so no case opened through the REST endpoint can release a message. Two analysts decide, and neither may be the creator of the message (ADR-0374 point 12). The case lists every list entry returned for both names with its list, id, name and score; a list that is too long to be shown, or not confirmed as complete, is never cleared and is alerted, and deciding CLEARED on it only has the names screened again. Only the latest hold counts, and its clearance is valid for one message and for exactly the findings on it. The message then goes through screening again, so a new finding stops it and a stronger one rejects it. One operator cannot take a message out of its hold by acknowledging it, because only a SENT message can be acknowledged; a rejection by one operator never sends it.
- **Repudiation:** a decided resolution cannot be changed and none can be deleted (triggers). It holds the evidence reference, both people and the times. Each step also publishes an audit event, a refused approval included. The event follows the stored decision; repeating the request publishes it again, so the row is the authoritative record.
- **Information disclosure:** findings are stored as hashes. The text for the compliance case, and the stored request of a hold, are erased once the case is open. A rejection keeps its fixed reason.
- **Denial of service:** a hold and the request for its case commit in one transaction. The case of a rejection is opened again until it succeeds. The request for the case of a hold is stored and sent again until aml-service reports a case with the key of the hold and the origin of the intake. A missing case of either kind is alerted after 10 minutes. A failure of the format check itself never rejects a message; it is retried and alerted. A record that cannot be processed goes to its own dead letter topic and does not stop the channel.
- **Residual risk:** the grant `transaction.search` is not limited to one account: a compromised swift-service identity could search any. The code asks only for the ordering account of a held message. A message can be stored without a creator, and some tokens carry no person id; such a message cannot be resolved or cleared here, only rejected or handled by the runbook. The person id is only as good as the identity provider that assigns it. The service cannot see a booking made by hand directly in the ledger, and does not recognise a debit in another currency that names nothing of the payment. The second person must confirm that check. A debit can still be made by hand between the check and the booking. Two people who act together can record a false answer; the evidence reference makes that visible afterwards.
- **Evidence:** `SwiftDispatchResolutionServiceTest`, `SwiftDispatchResolutionIT`, `AccountDebitAdapterTest`, `SwiftScreeningCasesTest`, `SwiftScreeningHoldIT`, `swift_rest_ext_test.rego`, `transaction_rest_ext_test.rego`.

### Independent review of a paused request (#20857)

The service admits ‘swift.send’ on
`/api/v1/swift/approvals/{id}/review`. A stale page, a different domain,
a duplicate vote or a second staff login for the maker must not authorize a retry.
GET and PATCH use the existing checker role and domain authorization. The
review handler requires a human maker, verified person separation and a
strongly authenticated human checker. Compare the immutable action, creation
time and request fingerprint with the pending row before the atomic vote.
A vote cannot invoke the original handler. The maker must resubmit the exact
command under native policy. See the shared ReviewedApprovalsTest and the
Admin UI disposition tests. Audit references only, keeping evidence and staff
identifiers out of client logs. Rollout depends on the domain gate in #15748.
