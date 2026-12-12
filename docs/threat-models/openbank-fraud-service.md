<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-fraud-service

STRIDE/DFD threat model for the fraud-detection bounded context, per ADR-0030 D2.
Money-path service (it sits in the synchronous payment path once wired). Reviewed in PR;
referenced from ADR-0084.

- **Status:** Draft (lightweight, first pass for ADR-0084 Phase 1 skeleton)
- **Last reviewed:** 2026-10-20
- **Owner:** fraud CODEOWNERS
- **Related ADRs:** ADR-0002 (hexagonal), ADR-0084 (fraud bounded context — this service),
  ADR-0032 (sibling sanctions/AML screening gate), ADR-0021/0073 (SCA),
  ADR-0065 (customer edge — device/IP context source), ADR-0067 (feature flags, four-eyes
  on money-path flips), ADR-0077 (DomainMetrics), ADR-0009 (Postgres-per-service)

## Kafka Streams shadow amendment (2026-10-25, #13888)

The opt-in velocity projection adds a Kafka source → local RocksDB/changelog →
versioned shadow-topic boundary. It is disabled by default and no verdict or Redis
feature-store adapter consumes its output. A dedicated TLS identity can read the
transaction-initiated source and write only shadow/internal topics. Internal topics
are pre-created; Delete is scoped to the one repartition topic for consumed-record
cleanup. The identity has no Create grant or write permission on the source.

The parser checks event type, identifiers, synthetic markers and business event time
before advancing stream time. Original source coordinates survive account
repartition; bounded event-ID state handles outbox redelivery separately from Kafka
transactional offset/state/output commits. Broker-backed tests exercise fresh-state
restoration and redelivery under read-committed observation. These are implementation
proofs, not a claim of human security review or production rollout.

Residual risks: CPU, heap, native memory and disk remain shared with the service;
degraded shadow metrics do not provide process isolation. Promotion requires measured
resource budgets. Account-derived output, changelogs and local state inherit the
retention/erasure obligations in ADR-0118. Bucket snapshots cannot answer arbitrary
historical point-in-time feature queries and must not be wired into a verdict until
the separate serving design and parity evidence are reviewed (ADR-0140 amendment).

## 0. Phase-1 posture (read first)

This is a **skeleton**. The rule engine holds a single deterministic **always-ALLOW** baseline
rule (`ruleVersion = "v0"`, score 0, reason `baseline-allow`) and **no payment surface calls it
yet**. Two consequences for this threat model:

- **Fail-open by construction.** Every verdict in Phase 1 is `ALLOW`. Per ADR-0084 §1, scoring
  unavailability degrades to `ALLOW` + alert during rollout (availability of payments beats an
  immature control); the failure mode is itself a feature flag so the posture can be flipped to
  fail-closed (`CHALLENGE`) once SLOs prove the service out. **The service provides no fraud
  protection until Phase 2 rules land and a surface is wired** — it must not be relied on as a
  control yet. The `fraud-monitoring` compliance control is therefore `partial`, not `enforced`.
- **No live blast radius.** Because nothing calls `POST /api/v1/fraud/score`, a compromise of this
  service cannot today block, challenge, or wave through a real payment. The threats below are
  written for the **target** state (surfaces wired) so the controls are designed in from the start.

## 1. Scope & assets

The fraud service is the **behavioural risk layer** protecting the customer and the bank from
unauthorized or manipulated transactions (as opposed to ADR-0032 AML/sanctions, which protects the
financial system). At maturity it is consulted synchronously in the payment hot path.

Assets protected, in priority order:

1. **Verdict integrity** — the ALLOW/CHALLENGE/REVIEW/DECLINE decision the payment surface acts on.
   A forged or tampered verdict directly enables fraud (false ALLOW) or denial of service (false
   DECLINE).
2. **Rule set + rule version** — the deterministic, versioned, code-reviewed rules (ADR-0084 §3).
   Rule LOGIC is code, never UI-editable; an unreviewed rule change is a money-path change.
2a. **Threshold sets** (`fraud_threshold_set`, ADR-0347) — the money figures the amount rules compare
   against, per rule and currency. Versioned, effective-dated, four-eyes-activated data. A
   tampered or self-approved set moves verdicts at scale exactly like a rule change.
3. **Scoring audit trail** (`fraud_scores`) — the immutable per-decision record; the reference
   fraud-rate dataset RTS Art. 18 needs and the evidence for every verdict.
4. **Behavioural aggregates** (Phase 2) — per-account/per-party velocity counters, known-payee
   sets, device history; derived from Kafka domain events.
5. **Counterparty pseudonyms** (`payee_history.payee_identifier`, ADR-0377 D3) — rails send the
   payee's normalised account identifier (IBAN or domestic account) on the authenticated
   service-to-service scoring call. fraud-service keys it on arrival with HMAC-SHA-256 under a
   service-held secret (`openbank.fraud.counterparty-hmac.key` + `key-id`, value `cp2:<keyId>:<hex>`)
   and stores only that keyed pseudonym; the raw identifier is never persisted, logged or published.
   An unkeyed hash would not do: the IBAN space per bank code is small enough to brute-force. The
   pseudonym is still personal data (re-identifiable by the key holder), so key custody sits with
   the service's secret store. With no key configured the counterparty is not used at all (metric
   `openbank.fraud.counterparty.key.missing`) — there is no unkeyed fallback. Follow-up: rotation
   as a dual-key read window (look up under the old and new key id, write under the new).

## 2. Data-flow diagram (textual)

```
                     ┌──────────────────── trust boundary: fraud-service ───────────────────────┐
 [Payment surface]   │                                                                            │
 ROLE_SERVICE   ──1──┼─▶ REST (FraudResource)  ──▶  FraudScoringService  ──▶  FraudRuleEngine     │
   JWT (Keycloak)    │      @RolesAllowed             (use case)              (pure domain)        │
   (Phase 2 caller)  │      POST /fraud/score              │                  BaselineAllowRule    │
                     │           │                         ▼                                       │
 [Operator]     ──2──┼─▶ (future review queue)     FraudScoreRepositoryImpl ──▶ [Postgres] ──3──   │
   JWT @RolesAllowed │                                     │                     fraud_scores       │
                     │                                     ▼                                       │
 [Kafka events] ──4──┼─▶ TransactionSignalConsumer ──▶ VelocityAggregateRepositoryImpl ────────  │
   transaction.init  │     (H1/H24/D7 rolling counters)    velocity_aggregates (Postgres) ──5──   │
                     │                              └──▶ PayeeHistoryRepositoryImpl ──────────  │
                     │                                    (per-account/payee history)  payee_history (Postgres) ──6──   │
                     └────────────────────────────────────────────────────────────────────────────┘
```

Trust boundaries crossed: (1) external caller → REST — in a deployed environment this means
namespaces `payments` (domestic-payment, sepa-payment, sepa-instant) and `fx` (fx-service), which
is what this service's NetworkPolicy admits; until issue #4221 it was crossed by nothing at all,
since no workload set `FRAUD_SERVICE_URL`; (3) service → Postgres;
(4) Kafka (`openbank.transactions.transaction.initiated`) → `TransactionSignalConsumer` → (5)
`velocity_aggregates` Postgres and (6) `payee_history` Postgres (ADR-0084 §3 v4 — same Kafka signal,
same trust boundary, no new topic). Domain layer (`FraudRuleEngine`, model) has **zero** framework
imports (ADR-0002), so verdict logic is unit-testable in isolation.

## 3. STRIDE analysis

| # | Element | Threat (STRIDE) | Mitigation | Residual |
|---|---------|-----------------|------------|----------|
| S1 | REST in | **Spoofing** — caller forges identity to obtain or influence a verdict | Bearer JWT (Keycloak); `@RolesAllowed("ROLE_SERVICE","ROLE_OPERATOR","ROLE_ADMIN")` on `score`; no `@PermitAll` endpoint | OPA fine-grained authz (ADR-0034) advisory, not yet enforced — *open* |
| T1 | Verdict | **Tampering** — a false ALLOW waves through fraud, or a false DECLINE denies a legitimate payment | Verdict is computed server-side in the pure domain from a versioned rule set; never accepted from the caller; the surface acts only on the response body | Phase-1 stub always ALLOWs (no protection yet) — accepted, documented §0 |
| T2 | Rule set | **Tampering** — an unreviewed/malicious rule flips verdicts at scale | Rules are code-as-config (no runtime mutation, ADR-0033); every change is a money-path PR (2 approvals + this threat model, ADR-0030); `ruleVersion` pinned into every persisted decision | Signed rule-set provenance — *planned* |
| T3 | `fraud_scores` rows | **Tampering** — direct DB mutation of the audit trail | App-only write path; reactive Panache; forward-only Flyway; rows are append-only (no update/delete in the adapter); DB creds via Vault (ADR-0017) in deployed env | DB-admin insider — infra scope |
| T6 | Threshold set (ADR-0347) | **Tampering / elevation** — one insider raises a threshold so fraud passes under it, or an M2M client or operator rewrites the figures | maker ≠ checker enforced three times: `Proposal.approve` (422), `CHECK (decided_by <> proposed_by)` in `V9`, and OPA (`risk-fraud-thresholds` admits only verified human ROLE_RISK/ROLE_COMPLIANCE/ROLE_ADMIN; `operator-fraud-write` excludes `fraud.thresholds.*`; machine principals vetoed at the allow head). `@RolesAllowed` excludes ROLE_OPERATOR/ROLE_API. Decision is a conditional UPDATE on `state = PROPOSED` (no lost update). `V10` removes DELETE/TRUNCATE and payload UPDATE from the application role itself (it owns the table): it keeps SELECT, INSERT and UPDATE only on the six decision columns, so the app cannot erase or rewrite a version (`FraudThresholdSetPrivilegeIT`, non-superuser owner). A proposal changes no verdict; only EXECUTED rows are read | Two colluding risk principals can still activate a bad set — the residual every four-eyes control carries; every set is attributed and content-hashed, and each verdict pins its version |
| T7 | Threshold set effective dating | **Tampering** — back-dating a set to rewrite which figures governed past decisions | `effectiveFrom` must not be in the past at propose; approval fixes `active_from` = max(effectiveFrom, approval instant); past `fraud_scores` rows keep the `threshold_set_version` they were scored under | DB-admin insider — infra scope (same as T3) |
| D3 | Threshold read | **DoS / fail-open** — no active set (deleted, mis-migrated) silently lets every amount through | Fails CLOSED: amount rules return REVIEW and the verdict carries `threshold-set-unavailable`; `GET /thresholds/active` answers 404. REVIEW, not DECLINE, so a config gap does not refuse every payment | A DB error on the read surfaces as a 500 like the velocity read; the caller's ADR-0084 §4 fail-open flag governs that case |
| R1 | Scoring decision | **Repudiation** — dispute over what verdict was returned for a payment | Every decision persisted immutably (`fraud_scores`: request context + verdict + `score` + `reasons` + `rule_version` + `threshold_set_version` + `created_at`); threshold-set rows record maker, checker, times, reason and content hash | Wire signed audit / evidence bundle (ADR-0029) — *planned* |
| I1 | Verdict reasons | **Information disclosure** — reason codes / score leak the rule logic to an attacker probing the boundary | Reason strings are coarse, non-PII (`baseline-allow`); endpoint role-gated to service/operator/admin, never customer-facing; customer-safe decline reason mapping is a surface concern | Reason-code taxonomy reviewed as Phase-2 rules land — *open* |
| I3 | Analyst review queue | **Information disclosure** — automated callers read staff investigation material | The fraud-specific policy prohibits machine principals on `fraud.review.read`, using the phase-two verified service-account classifier (absent or invalid markers are not staff). Human operator, administrator and compliance access remains subject to existing staff grants. Scoring and other services' read policies are unchanged | Policy source and generated bundle are covered by allow/deny regressions; deployment and runtime enforcement require separate verification |
| I2 | Metrics / persisted columns | **Information disclosure / DoS** — high-cardinality labels enable per-customer inference, PII leakage or TSDB exhaustion | `openbank_fraud_scores_total` is tagged by `verdict` (a closed 4-value set) and `rail`, which `FraudMetricsAdapter` bounds to the five verified caller values plus `unknown`; arbitrary request strings never become labels. No account/party/amount is a metric label (ADR-0077). `account_id`/`counterparty_id` live only in access-controlled row columns. `/q/metrics` is cluster-internal | Low — both label domains are bounded and regression-tested |
| D1 | Scoring path | **DoS** — flood of `/score` calls, or a slow rule set, starves the payment hot path | Reactive non-blocking stack; per-service k8s limits; latency budget p99 ≤ 150 ms (ADR-0084); **fail-open** flag bounds caller blast radius if the scorer is slow/unavailable | Gateway rate-limiting — infra scope; load test before enforce phase |
| E1 | Roles | **Elevation** — a read/operator role obtains a privileged action | Single endpoint, no privilege tiers within it yet; deny-by-default once OPA enforce is on (ADR-0034) | OPA still advisory — *open* |
| S2 | OIDC client secret | **Spoofing (shared-credential blast radius)** — fraud reuses the shared `openbank-services` Keycloak confidential client / shared Vault key (like the rest of the fleet). Compromise of that one key mints tokens accepted across services. | Secret Vault-projected (never in git/state); confidential (not public) client; endpoint additionally requires a service/operator/admin role | **Shared-credential blast radius accepted for sandbox only.** Dedicated Vault path + per-service Keycloak client = hardening before prod. **Prod go-live requires the second money-path approver to sign off this residual** (ADR-0030). — *open* |
| T4 | Bundled ONNX model | **Tampering** — a modified `baseline-fraud-v1.onnx` on the classpath changes shadow-score behaviour without a rule-set code review (T2's mitigation is code-as-config; a binary model artifact isn't source-reviewable the same way) | Model file is repo-committed (in `src/main/resources`, same PR review + signed-commit gate as code, ADR-0030); loaded from the service's own classpath only, never a runtime-fetched path; `OnnxFraudModel.loadSession` catches any parse/load failure and disables shadow scoring rather than propagating a bad model | No cryptographic signature/provenance on the model artifact itself yet — deferred to ADR-0141's model registry (model card + artifact signing reusing ADR-0121's chain), *tracked, not blocking since output stays shadow-only (never affects a verdict) until ADR-0139 phase 3* |
| D2 | ONNX Runtime session | **DoS** — a malformed/oversized `.onnx` payload consumed pathologically by ONNX Runtime's native inference engine stalls or crashes the JVM | Model is a fixed, repo-bundled, size-known (269 B) artifact — never accepts an externally-supplied model at runtime; `scoreShadow` wraps inference in a try/catch and degrades to `null` (rules-only) rather than propagating | Native-library CVEs in `onnxruntime` itself — covered by the fleet's existing Trivy/SBOM scan (ADR-0121), not a fraud-service-specific gap |
| S3 | account-service REST call | **Spoofing** — `AccountServiceClient`'s M2M call (fraud-hold partyId lookup) is impersonated or its response is trusted uncritically | Same shared `openbank-services` OIDC client every outbound caller in this fleet uses (S2's residual applies identically); response is used ONLY to resolve `partyId` for a marketing-suppression signal, never to gate a scoring verdict or a payment | Shared-credential blast radius — same *open* item as S2 |
| T5 | `fraud_hold` row / `fraud.hold_changed` event | **Tampering/DoS** — a forged or flooded hold event could suppress marketing indefinitely for arbitrary parties, or a compromised producer could fabricate holds | Trigger is server-computed only (repeated REVIEW verdicts already in `fraud_scores`, never caller-supplied); event published only via the transactional outbox (ADR-0050), never a direct emit; consuming side (engagement-service) treats the signal as advisory (targeting exclusion only) — **never an account/payment restriction**, bounding the blast radius of a forged event to "this party sees fewer marketing surfaces," not a financial action | Kafka topic has no application-layer message signing yet — same posture as every other domain-event topic in this fleet |
| I3 | `fraud.hold_changed` payload | **Information disclosure** — `partyId`/`accountId` on the wire | Same class of identifier already in `fraud_scores.account_id`/`counterparty_id` (I2); topic is mTLS, in-cluster only, consumed by one authorized service | Low — no new PII category |

## 4. Key invariants (must never regress)

- The **verdict is always computed server-side** from the versioned rule set; it is never read from
  the request body.
- Every `score()` call **persists exactly one immutable `fraud_scores` row** with the `rule_version`
  that produced it — no verdict without an audit trail.
- The **domain layer is framework-free** (ADR-0002); the rule engine is deterministic and
  unit-tested in isolation.
- **No endpoint is `@PermitAll`** — `/api/v1/fraud/score` is role-gated.
- Rule logic is **code** — no runtime-mutable rule engine (ADR-0084 §3); every rule change is a
  money-path PR and bumps `ruleVersion`.
- Money thresholds are **data** (ADR-0347): no money literal in `domain/rules`; the engine takes
  the active `FraudThresholdSet` as an argument; only an EXECUTED set approved by a principal other
  than its proposer is ever read; no active set ⇒ REVIEW, never ALLOW.
- The verdict type is shared with the rails (`openbank-libs-fincrime`, ADR-0353); its
  consumer-only `UNKNOWN` is **never rendered by a rule nor emitted on the wire** — `RuleHit`
  rejects it and `POST /api/v1/fraud/score` answers 500 rather than put it in a response.
- Fraud score labels are **low-cardinality and PII-free**: `verdict` is a closed set and `rail`
  is a five-value allow-list plus `unknown`; never account/party/amount/id or raw caller text
  (ADR-0077).

## 5. Open items / follow-ups

- **Phase-1 fail-open / no protection (§0).** The stub always ALLOWs and is unwired; this is *not*
  yet a control. Phase 2 (real velocity/behavioural rules + signal-plane aggregates) and surface
  wiring (shadow → challenge → enforce, ADR-0084 §4) close this. Until then `fraud-monitoring` is
  honestly `partial`.
- **Surface integration not yet built:** no gitops/ArgoCD manifest, no payment-surface call. The
  service is inert; deployment is a separate follow-up.
- **Dedicated OIDC credential (S2):** provision a per-service Vault path + dedicated confidential
  client before prod; sandbox risk-accepted.
- **OPA enforce (S1/E1):** authz is advisory; enforce fine-grained policy (ADR-0034) before the
  enforce rollout phase.
- **Signed audit / evidence bundle (R1, ADR-0029 D2)** for non-repudiation of verdicts.
- **`velocity_aggregates` has no redelivery guard (v4 finding, T-class).** Unlike the new
  `payee_history` upsert (guarded on `last_transaction_id`), a redelivered/duplicate Kafka message
  for the same underlying transaction still double-counts `velocity_aggregates.transaction_count`
  and `total_amount` — a pre-existing gap surfaced during the v4 work, not newly introduced. Adding
  the same idempotency-key guard there is a follow-up, not blocking v4 (payee_history's fail mode —
  a payee wrongly appearing established a message earlier than it should — is materially less
  severe than velocity's — an inflated count nudging REVIEW).
- **Load test the p99 ≤ 150 ms latency budget** before flipping any surface to challenge/enforce.

## 6. Change log

- **2026-10-28** — **Bounded the fraud-score `rail` label (#12920).** The API remains compatible
  and still accepts any non-blank rail string, but `FraudMetricsAdapter` now emits only the five
  verified caller rails (`SEPA`, `SEPA_INSTANT`, `DOMESTIC`, `FX`, `CARD`) and buckets every other
  value as `unknown`. This removes caller-controlled Prometheus cardinality without changing the
  persisted request or verdict. Regression coverage collapses 26 distinct hostile/unknown values
  into one series and preserves known-rail counters. Rollback: revert; raw caller-controlled label
  cardinality returns.
- **2026-10-24** — **Verdict type moved to `openbank-libs-fincrime` (ADR-0353, #13439).** The
  four rails mirrored `FraudVerdict` with an extra consumer-side `UNKNOWN`; there is now one type
  for producer and consumers. Wire values unchanged (`ALLOW/CHALLENGE/REVIEW/DECLINE`). New
  fail-closed guards: a rule cannot render `UNKNOWN`, and the score response refuses to emit it, so
  no rail can receive from this service a value it was told never to trust. Rollback: revert the
  PR; no data or contract change.
- **2026-10-21** — **Least privilege on `fraud_threshold_set`** (V10, follow-up to #13457). V9's
  trailing `GRANT ALL ON ALL TABLES IN SCHEMA public TO openbank` was a no-op (the app role owns
  the database), but it left the owner able to DELETE/TRUNCATE the threshold-set audit record.
  V10 revokes everything from the owner role on that table and grants back SELECT, INSERT and
  column-scoped UPDATE on the decision columns only. Residual: a principal running arbitrary SQL
  as the owner can re-grant or DROP — separating migration and runtime roles is the control for
  that, not taken here. Rollback: `GRANT ALL ON fraud_threshold_set TO CURRENT_USER`.
- **2026-10-20** — **Fraud rule money thresholds moved from Kotlin constants to versioned,
  four-eyes-activated data** (ADR-0347, #13437). New table `fraud_threshold_set` (V9) seeded with
  exactly the six previous constants as version 1, so verdicts are unchanged on rollout; new
  column `fraud_scores.threshold_set_version`. New admin surface `/api/v1/fraud/thresholds/**`
  (propose / decide / pending / active), ROLE_RISK/ROLE_COMPLIANCE/ROLE_ADMIN only, OPA actions
  `fraud.thresholds.{propose,decide,read}` with machine principals vetoed and the operator
  blanket grant excluded. New threats T6, T7, D3 above. This is the first runtime write path to a
  fraud control. Before it, the control was protected by having no such path; now authz and
  four-eyes protect it. Rollback: revert the change; the V9 rollback note applies only while
  version 1 is the sole activated set.

- **2026-10-15** — Scope the analyst review queue to staff callers in the fraud policy.
  The action-specific prohibition applies to machine principals, including absent or invalid
  verified service-account markers, including when an independent role grant matches. Existing
  human operator, administrator and compliance grants remain intact; the named scoring
  grant and unrelated service reads are unchanged. The bundle and pod policy checksum
  are generated from source. Local policy tests establish the decision contract only;
  they do not establish deployed enforcement or replace required review. Rollback:
  revert the source change and regenerate the fraud bundle and checksum.
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `fraud_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.
- **2026-11-10** — **`fraud_outbox` moves onto the kernel outbox repository** (ADR-0327 phase 2). Claim, markSent, markFailed, count and purge now run the shared `AbstractPanacheOutboxRepository` SQL instead of a service-local copy. Two behaviour changes: events of one party are claimed head-first, so a failed `fraud.hold_changed` blocks later events for that party until it is retried or goes DEAD (ordering preserved under several replicas); and retries back off exponentially via `next_attempt_at` instead of every poll. Tampering/DoS (T5): unchanged. The event is still written only in the hold transaction and the trigger is still server-computed. A poisoned row now parks one party's events, not the whole batch, and `OutboxDeadRate` alerts on it. No new endpoint, caller, privilege or data field.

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

- **2026-08-09** — Boundary (1) gains its first real callers (issue #4221). No new *kind* of
  boundary: the inbound REST surface, its `@RolesAllowed`/`@Authorize` gates, the rule engine and
  every stored artefact are untouched. What changes is that boundary (1) — described above as the
  "(Phase 2 caller)" — had **never once been crossed in a deployed environment**. All four scoring
  clients (domestic-payment, sepa-payment, sepa-instant, fx-service) resolved
  `${FRAUD_SERVICE_URL:http://localhost:8133}` with the variable unset in every workload, so each
  dialled its own pod, was refused, and the fail-open `FraudScoringAdapter` returned a synthetic
  ALLOW. `fraud_scores` held 0 rows fleet-wide. Wiring the four workloads to
  `fraud-service.fraud.svc:8133` makes `gen-network-policies.py` derive the corresponding ingress
  edge, so this service's NetworkPolicy now admits namespaces `payments` and `fx` (previously
  `admin-ui` only). Security-relevant in both directions, and worth stating plainly:
  - **Reduces** a real risk. Every payment on all four rails was scored by a fail-open stub, and
    the WARN it emitted per payment ("shadow ALLOW") is indistinguishable in aggregate from a
    genuinely quiet risk engine. The RTS Art. 18 baseline ADR-0084 §4.1 assumes is now actually
    being collected rather than assumed.
  - **Adds** exposure worth naming. Two namespaces reach this service's REST surface that could
    not before, and `fraud_scores` starts receiving live money-path amounts, currencies and
    account identifiers at payment volume for the first time. Ingress remains least-privilege
    (derived per-namespace, not opened wildly), callers still present a Keycloak JWT and are still
    gated by `@RolesAllowed`, and the storage contract is unchanged.
  - **No verdict is acted on.** Every call site is shadow-only — `shadowFraudScore`
    (domestic/sepa), `scoreFraudShadow` (sepa-instant) — and logs a non-ALLOW outcome without
    influencing payment flow. The `*_FRAUD_ENFORCEMENT_ENABLED` flags that would change that have
    no reader in Kotlin today. Flipping enforcement is a separate, runbook-gated change and needs
    its own threat-model entry, including the load test §5 already requires before any surface
    moves to challenge/enforce.
  - **Rollback**: remove `FRAUD_SERVICE_URL` from the four workloads and regenerate network
    policies. That restores the fail-open stub, i.e. the state described above — which is a
    return to unmeasured risk, not to safety.
- **2026-08-08** — ADR-0220 D3.5 fraud-hold signal (issue #2749): two NEW trust boundaries,
  documented in S3/T5/I3 above. This is fraud-service's **first-ever Kafka producer** (every
  prior grant was Read-only, `openbank.fraud.hold.changed`, `kafka-fraud-mtls.yaml`) and its
  **first-ever outbound REST call** (`AccountServiceClient` → account-service, resolving
  `partyId` from `accountId`). Deliberately conservative on both the trigger and the target: the
  trigger is repeated REVIEW verdicts within a rolling window (no new DECLINE rule — `FraudRuleEngine`
  is unchanged, `ruleVersion` unbumped, and this cannot influence a scoring verdict, only observe
  ones already computed and persisted), and the signal is consumed by engagement-service ONLY as
  a marketing-targeting exclusion (`AdverseState.FRAUD_HOLD`) — it never touches account status,
  never freezes anything, and has no path back into the payment hot path. New `fraud_hold` table
  (one row per party, auto-expiring — no manual clear mechanism exists in this service, by
  design: there is no fraud-case/investigation lifecycle to resolve one from) and a standard
  ADR-0050 transactional outbox (`fraud_outbox`) publishing `fraud.hold_changed`
  (`{partyId, accountId, active, reason, ruleVersion, occurredAt}`) atomically with the hold
  write. Both the raise path (`FraudHoldService.maybeRaise`, called from `FraudScoringService.score`
  in the same fire-and-forget, exceptions-swallowed slot as the existing ML shadow pass) and the
  expiry sweep (`FraudHoldService.sweepExpired`, hourly `@Scheduled`) never affect the returned
  `FraudScore` or the money-path scoring latency. Rollback: revert the commit; drop `fraud_hold`/
  `fraud_outbox` (safe while inert — no other consumer reads either table); the account-service
  client and Kafka producer grant can be removed independently since nothing else depends on them.
- **2026-08-07** — Malformed `POST /api/v1/fraud/score` bodies answered 500, not 400 (#3923). Nothing validated `currency` at the HTTP boundary, and Jackson **coerces** a wrongly-typed JSON scalar into `String` rather than rejecting it — `{"currency": false}` deserialises to the five-character `"false"`. That reached `fraud_scores.currency`, a `varchar(3)`, and Postgres raised `22001 value too long`, surfacing as a Hibernate `DataException` and, with no mapper for it, a **500** from `GenericExceptionMapper`. Found by the 2026-08-03 `api-fuzz-authenticated` run as this service's only `Server error`. **No trust boundary moves:** the endpoint, its `@RolesAllowed`/`@Authorize` gates and every caller are unchanged, and the new guard runs AFTER authorization — the change is purely which status a rejected request carries. It is still security-relevant twice over: a 5xx on a money-path service charges its error budget for someone else's bad request, and it hid a real input reaching storage untyped. Validation is `require` (-> `IllegalArgumentException` -> 400 via libs-runtime's `CommonExceptionMappers`), never a service-local `ExceptionMapper` — a second mapper for one JDK type is picked non-deterministically per request (#526). The bound is the storage contract (exactly three upper-case ISO 4217 letters), so it cannot drift back from the column. Rollback: revert the commit, which restores the 500.
- **2026-08-05** — Prohibit the customer-edge M2M principal from `fraud.score` (#3734).
  `operator-fraud-write` was role-only over the whole `fraud.*` namespace, and `rules.yaml`'s
  `role_action_matrix` grants `fraud.score` to `ROLE_OPERATOR`. The customer-facing edge identity
  (`service-account-openbank-edge`, HUMAN-classified, ROLE_OPERATOR) was therefore admitted to
  the real-time scoring gate via base `matrix-allows` — the same escalation class fixed for
  interest in #3698. Fleet caller audit: **no fraud caller exists in customer-edge at all** (no
  `fraudServiceUrl` anywhere in the edge); the only M2M scorer is the shared backend client
  (fx-service shadow scoring, graduated via `service-fraud-scoring`). Tightening is two-layered:
  `operator-fraud-write` now excludes every `service-account-*` principal (which also closes any
  FUTURE `fraud.*` rule shape to M2M), and an edge-scoped `prohibited` clause vetoes
  `fraud.score` at the allow head, beating the matrix grant. Edge-scoped rather than
  all-service-accounts because the shared client IS the legitimate scoring caller. The analyst
  review-queue read (`fraud.review.read`) rides base `operator-read-any` — the pre-existing
  fleet-wide M2M read over-grant, tracked separately in #3734, out of scope here. Falsified by
  `fraud_rest_ext_test.rego` (stripping either layer turns 3 of 6 tests red); the ext moved from
  a generator heredoc to a standalone `fraud_rest_ext.rego` so `opa test` can load it. Rollback:
  revert the ext — no live caller is lost, as no edge fraud path exists.
- **2026-06-23** — ADR-0084 §2 Phase 2: Kafka signal plane implemented.
  New asynchronous trust boundary: Kafka topic `openbank.transactions.transaction.initiated` →
  `TransactionSignalConsumer` (`@Incoming @Blocking`) → `VelocityAggregateRepositoryImpl` →
  `velocity_aggregates` Postgres table (Flyway V2). `FraudRuleEngine` bumped to `v2` with two
  deterministic rules: `VelocityH1ReviewRule` (≥ 10 transactions/h → REVIEW, delta 30) and
  `VelocityH24ReviewRule` (≥ 50 transactions/24h → REVIEW, delta 20). Both rules fire in
  **shadow mode only** — no payment surface has been wired yet. `ScoreRequest` enriched with
  `velocityH1Count`/`velocityH24Count` (defaults 0; backward-compatible with all callers).
  **New STRIDE additions**: S3 (Kafka spoofing — cluster-internal topic, no mTLS yet; accepted
  for sandbox), T4 (Tampered transaction amount/account in transit), I3 (velocity_aggregates
  contain account_id but no PII beyond what fraud_scores already held; DB access-controlled).
  Rollback: remove Kafka consumer config + revert FraudRuleEngine to v1 + drop velocity_aggregates
  table. No new HTTP endpoint; no change to `/api/v1/fraud/score` contract.

- **2026-07-07** — ADR-0084 §3 v3 (issue #529): rule set expanded, no new trust boundary.
  `FraudRuleEngine` bumped to `v3` with two amount-based rules: `LargeSingleTransactionReviewRule`
  (single transaction ≥ threshold → REVIEW, delta 25) reading only `ScoreRequest.amount` (present
  since Phase 1), and `VelocityH1HighValueReviewRule` (rolling 1h transacted amount ≥ cap → REVIEW,
  delta 35) reading a new `ScoreRequest.velocityH1TotalAmount` field sourced from the *existing*
  `velocity_aggregates.total_amount` column (already persisted by the Phase-2 signal plane, no
  schema change). Both rules fire in shadow mode only, same as v2. No new data source, no new
  Kafka topic, no new endpoint — asset/threat inventory (§1–§4) is unchanged. T2 (rule-set
  tampering) mitigation continues to apply: both rules are code-as-config, reviewed in this PR
  under the existing money-path 2-approval gate. Rollback: revert `FraudRuleEngine` to `v2`
  (`ScoreRequest.velocityH1TotalAmount` defaults to zero and is additive/backward-compatible, so no
  data cleanup is required on rollback).

- **2026-07-08** — ADR-0084 §3 v3 follow-up (PR #546, adversarial review finding): cross-currency
  false-ALLOW fixed, no new trust boundary. The initial v3 cut compared raw `BigDecimal` amounts
  against a single currency-blind threshold per rule — a large EUR payment (e.g. EUR 480,000,
  worth roughly CZK 12,000,000) could sail under a CZK-calibrated cap (CZK 500,000), a genuine
  T1-class verdict-integrity gap (false ALLOW on a large payment). Both v3 rules now key their
  threshold off `ScoreRequest.currency` via a `Map<String, BigDecimal>` (CZK/EUR populated; see
  ADR-0084 for the exact figures). **An unmapped currency now fails CLOSED** — the rule fires
  REVIEW unconditionally rather than silently never firing — consistent with this service's
  existing "no silent pass on missing signal" posture (velocity rules are silent-on-zero only for
  *mapped* currencies; the count is genuinely known to be zero, whereas an unmapped currency means
  the rule has no calibrated threshold at all and cannot be trusted to stay silent). This changes
  no data source, no endpoint, and no trust boundary — asset/threat inventory (§1–§4) unchanged.
  Deliberately did **not** add a synchronous FX-conversion call into the scoring path (would be a
  new cross-service dependency with its own fail-open/closed decision — out of scope for this fix).
  Rollback: revert to the single-threshold v3 rules (git revert this commit); no data migration.

- **2026-07-09** — ADR-0084 §3 v4 (issue #625): new-payee + high-amount combination rule
  implemented, closing the roadmap item deferred at Phase-1 launch for lack of a payee-history
  signal. New asynchronous data path within the **existing** Kafka trust boundary: the same
  `TransactionSignalConsumer` that updates `velocity_aggregates` now also reads `targetAccountId`
  from `openbank.transactions.transaction.initiated` (already published by transaction-service,
  simply not previously consumed) and upserts `payee_history` (V3__create_payee_history.sql) via
  `PayeeHistoryRepositoryImpl` — a new (account_id, payee_identifier) table, no new Kafka topic, no
  new consumer, no new HTTP endpoint. `ScoreRequest` gains `isNewPayee: Boolean` (default `false`),
  set server-side in `FraudScoringService.enrichWithPayeeHistory` from the payee_history lookup —
  never accepted from the caller, same non-negotiable as every other scoring input (§4 invariants).
  `FraudRuleEngine` bumped to `v4` with `NewPayeeHighAmountReviewRule`: REVIEW when `isNewPayee` AND
  amount exceeds a per-currency threshold set at roughly half of `LargeSingleTransactionReviewRule`'s
  (CZK 250,000 / EUR 10,000) — same `Map<String, BigDecimal>` fail-closed-on-unmapped-currency
  pattern as the v3 amount rules (T2 mitigation: code-as-config, reviewed under the money-path
  2-approval gate).
  **New consideration — idempotent replay (T-class, `payee_history` specific):** unlike the
  pre-existing `velocity_aggregates` upsert (which has no redelivery guard and double-counts on a
  redelivered Kafka message — a known, not newly introduced, gap), the `payee_history` upsert guards
  on `last_transaction_id` (the signal's `aggregateId`) so a redelivered/duplicate message for the
  same underlying transaction does not double-count `payment_count` or flip an established payee
  back to appearing new. Verified against a real Postgres in `PayeeHistoryRepositoryImplIT`.
  **Information disclosure (I-class):** `payee_identifier` is an internal account UUID (as text),
  the same class of identifier already held in `fraud_scores.counterparty_id` — no new PII category.
  Rollback: revert `FraudRuleEngine` to `v3` (`ScoreRequest.isNewPayee` defaults to `false` and is
  additive/backward-compatible, so no data cleanup is required); `payee_history` table can be
  dropped independently since nothing else reads it.

- **2026-07-12** — ADR-0139 phase-1b: `OnnxFraudModel` replaces the throwaway
  `BaselineFraudModel` behind `MlModelPort`. New asset: a repo-bundled ONNX model file and an
  in-process ONNX Runtime native dependency (`com.microsoft.onnxruntime`). No new trust boundary,
  no new endpoint, no new data source — the adapter is purely a serving-engine swap behind the
  existing shadow-mode plane (`FraudScoringService.runShadow`, output logged, never honoured).
  **New STRIDE additions**: T4 (unsigned model artifact — accepted risk until ADR-0141's registry
  lands, since output stays shadow-only), D2 (native inference engine DoS — bounded by a
  fixed/repo-bundled model and try/catch degrade-to-null). Rollback: revert this commit
  (`BaselineFraudModel` restored verbatim); no data migration, no config change.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-11-04** — **Null rule entry in a threshold proposal answers 400 (#14783).** `POST /api/v1/fraud/thresholds/proposals` (inbound REST, `FraudThresholdResource`) now rejects a rule whose currency map is JSON `null` with 400 via `requireNotNull`, instead of a 500 from a Kotlin null dereference. Input validation only: no new endpoint, role, data flow or trust boundary; authorization (`ROLE_RISK`/`ROLE_COMPLIANCE`, four-eyes decide) is unchanged. **STRIDE:** D (malformed input no longer produces an unhandled server error; nothing is persisted). Rollback: revert the commit; no data or config change.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

### Count-pack SHADOW epoch ledger

Publishers submit signed exact replay evidence with independent approval. The ledger records the
bounded envelope and artifact lineage in an append-only PostgreSQL table: the epoch primary key
admits one writer per epoch, a predecessor foreign key with an `epoch - 1` check forbids gaps, a
unique proposal id forbids reuse, and a trigger rejects every UPDATE and DELETE. Readers verify
their selected envelope again and pin it for one evaluation. A rollback is a new approved signed
epoch. The live threshold rules read their existing table.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-02 — Model-card enforcement switch reaches the bean (ADR-0141)

**Tampering.** `openbank.ml.require-signature` now reaches `OnnxFraudModel` through an explicit `@Inject` constructor with no Kotlin default; before, a defaulted sole parameter meant the bean could be built through a generated no-arg constructor and the configured value did not apply. Default and deployed behaviour are unchanged (advisory; no environment sets the flag). A booted test with the flag `true` proves a missing or mismatched model card is refused and the shipped card loads. No new endpoint, caller, data or event. Rollback: revert.

## 2026-12-08 — MCP proposal origin, shadow evidence and staff aggregate (ADR-0384)

**Spoofing and information disclosure.** The existing scoring route accepts a closed instruction
origin, bounded client id and non-negative proposal age. The dedicated
`service-account-openbank-delegation` identity may call only `fraud.score`; the customer-edge veto
and the staff-only review/summary reads remain in force. Its scoring call uses a parallel private-CA
mTLS listener on 8443 with TLS 1.3 and the existing OIDC and namespace/port NetworkPolicy controls;
HTTP 8133 remains for callers not yet migrated. Synthetic classification is derived from the
authenticated service-to-service taint, never a caller-supplied boolean.

The ordinary rule result is unchanged. The additive channel observation uses closed reason codes,
a capped score and a pinned model version. Its staff summary aggregates by verdict, reason and model
version over a bounded window and excludes synthetic rows. It returns no account, party, proposal,
amount or payee value. Fraud history queries are restricted to the same account and prior MCP-origin
rows. Rollback: remove the new caller and summary route and revert the additive response mapping;
archive the V14 evidence columns rather than deleting recorded audit history.

## 2026-12-12 — Quarkus 4 and Jackson 3 platform port

Measured 2026-12-12 on the migration branch, merged with `main`.

- **Contract replay.** 3 pact classes, 9 interactions, 0 failed, 1 skipped (skips are broker-sourced classes that run only with a broker URL).
- **Served OpenAPI.** `oasdiff` of the generated `/q/openapi` against `main` shows no endpoint or schema change. The only difference is that Quarkus 4 no longer lists local `servers` entries in the generated document.
- **Exception types.** Jackson 3 parse failures are unchecked (`JacksonException` is no longer an `IOException`); the enforced `jackson3-ioexception-catch` gate fails any `IOException`-only catch around a Jackson 3 parse in `src/main`.
- **Logging.** Quarkus 4 ignores the scalar `quarkus.log.console.json`; the config uses `json.enabled`, enforced by `json-logging-extension-present`. No log field is added or removed.

Rollback: revert the platform port; no schema, topic or stored-data change is involved.
