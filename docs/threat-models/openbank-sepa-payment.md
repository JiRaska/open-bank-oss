<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — sepa-payment-service

- **Date:** 2026-06-17
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **Money-path** bounded context.
- **Service ADR:** see `docs/adr/`; platform controls per ADR-0029/0030/0034.

## 1. Scope & purpose

SEPA Credit Transfer (standard, non-instant): create payment, query, status. Cross-border EUR
value transfer — a primary fraud target; clears via batch/clearing rather than instantly.

## 2. Data flow (DFD)

```
[Operator/Payments role, channels] --> (REST /api/v1/sepa-payments) --> [sepa-payment-service] --> [(Postgres: sepa_payments)]
                                                                              |
                                                                              +--> [(sepa_payment_outbox)] --> [Kafka events] --> clearing/ledger
                                                                              |
                                                                              +--> [fraud-service] (shadow, OIDC CC / mTLS, fail-open)
                                                                              |
                                                                              +--> [clearing-simulator] (pacs.008 out / pacs.002 in; OIDC CC; ADR-0104 D3; flag-gated)
                                                                              |
                                                                              +--> [document-service] (GET /templates + POST /templates/preview; OIDC CC; ADR-0248 #3; synchronous, customer-triggered only)
```

- **External entities:** payment-initiating channels/operators, downstream clearing & ledger,
  clearing-simulator (scheme network proxy; swap-point for real SCT scheme connector),
  document-service (confirmation-document rendering, non-persisting).
- **Trust boundaries:** caller↔service (mTLS+OIDC+OPA); service↔Postgres/Kafka;
  service↔fraud-service (OIDC client-credentials + mTLS, internal cluster-only, shadow/read-only);
  service↔clearing-simulator (OIDC client-credentials; cluster-internal; pilot flag off by default);
  service↔document-service (OIDC client-credentials; cluster-internal; synchronous, read-only from
  this service's perspective — see §5b).
- **Assets:** payment instructions, amounts, debtor/creditor IBANs.

## 3. Authn/Authz

- `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")` on initiation; read includes `ROLE_VIEWER`.
- OPA enforce; SCA for customer-initiated transfers.
- Four-eyes approval-decide endpoint: same role set as the gated action, plus a domain-level
  segregation-of-duties check (checker id != maker id) — see §4a.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Forged initiation | OIDC + role; mTLS for service callers |
| **S**poofing | Forged `pacs.002` ACSC from clearing-simulator (ADR-0104 D3) | clearing-simulator is cluster-internal only; OIDC CC verifies identity; `Pacs002Reader` validates XML schema before parsing; scheme accept moves payment to PROCESSING (money does not leave until settlement) |
| **T**ampering | Alter amount/IBAN in flight | Server-validated, immutable once accepted; audit |
| **T**ampering | Reuse an `Idempotency-Key` with a different payment body so the first payment's response is replayed for the second (#10916) | Key bound to a request fingerprint (method + path + canonical body, `RequestFingerprints`) and claimed atomically in Redis before the use case runs; mismatch refused 409 `IDEMPOTENCY_KEY_REUSED`, concurrent duplicate 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`, nothing created. Durable second check: `sepa_payments.request_hash` (V12) refuses a reused key after the Redis record expired. Rows/records written before this change carry no fingerprint and still replay by key alone |
| **R**epudiation | Deny initiating a transfer | AuditEvent + SCA evidence + correlation id |
| **I**nfo disclosure | Payment history harvesting | AuthZ scoping; `ROLE_VIEWER` owner-scoped read |
| **I**nfo disclosure | Domain metrics leak PII / enable per-payment inference via high-cardinality labels | `DomainMetrics` low-cardinality contract (ADR-0077): the `openbank.outbox.backlog` gauge is tagged only by `service` (`"sepa-payment"`) — never a payment id, debtor/creditor IBAN, amount, or any PII. The gauge exposes only a read-only **count** of processable (PENDING + FAILED) outbox rows, cached and refreshed off the scrape thread (no DB query on the Prometheus worker thread). `/q/metrics` is cluster-internal |
| **D**oS | Initiation flooding | Rate limit; idempotency |
| **E**oP | Viewer initiates transfer | Distinct `ROLE_PAYMENTS`; deny-by-default |

## 4a. Four-eyes approval (ADR-0155) — STRIDE supplement

`PATCH /status` (`sepaPayment.transitionStatus`) is a money-path action OPA (`rest.rego`)
flags `four_eyes_required` (issue #395 fixed the scope/verb match that had silently disabled
this fleet-wide). New endpoint `PATCH /api/v1/sepa-payments/approvals/{id}` lets a DIFFERENT
operator decide the resulting `PendingApproval`; the maker retries `PATCH /status` with an
`X-Approval-Id` header. **`authz.four-eyes.enforce` stays `false` in this PR** — the
`ApprovalStore`/endpoint are wired and tested, but blocking is a deliberate follow-up flip,
not bundled here (see ADR-0155).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")` + OPA `@Authorize(action="sepaPayment.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own request (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer, and `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real person |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different request | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding |
| **T**ampering / **E**oP | (slice 5 of #10041) Two racing requests both pass the store's status check before either writes: two checkers each told their (contradictory) decision was recorded, or one `APPROVED` approval spent by several concurrent retries — one four-eyes approval unlocking the gated action N times. A late write after TTL expiry also recreated an evicted approval | `RedisApprovalStore.decide`/`markExecuted` replace the record only through a single-key Lua compare-and-set against the exact bytes read (`PENDING`→decided, `APPROVED`→`EXECUTED`); a loser gets `InvalidApprovalStateException`, a vanished key stays vanished. `AuthorizeInterceptor` proceeds only when its own `markExecuted` returns the claimed record. Proven by `RedisApprovalStoreIT` (real Valkey, all racers forced through one read snapshot), which goes red against the pre-CAS store (8/8 consumers succeeded; 2/8 checkers). Residual: an `EXECUTED` claim does not prove the business write committed (separate transactions) — see `docs/runbooks/atomic-four-eyes-approvals.md` |
| **E**oP | `authz.four-eyes.enforce=true` on an instance with no `ApprovalStore` bean silently proceeded without a second approver (logged only) | Fails closed: `PolicyDecisionException` → 503 through the shared infrastructure-error mapper (ADR-0155 amendment) |
| **R**epudiation | No record of who approved a gated transition | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself (Redis, TTL-bounded — see ADR-0155 Negative consequences: not yet a permanent audit trail) |
| **I**nfo disclosure | Approval id enumeration reveals payment/action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a random UUID (`RedisApprovalStore`, not sequential) |
| **I**nfo disclosure | (issue #5679) `GET /api/v1/sepa-payments/approvals` lists every pending four-eyes request with its `makerId` and age | Role-gated `ROLE_OPERATOR`/`ROLE_ADMIN` + `@Authorize(action = "sepaPayment.approval.read")`; the payload carries approval metadata only — the action name, the resource id and who asked — never payment amount, IBAN or other payload content, which stay behind the existing read-role gate (I1 above). Limit clamped to 200 — an unbounded query parameter over a Redis scan is a trivially reachable amplification. Deliberately NOT filtered to exclude the caller's own requests: hiding a maker's request from them would not stop them attempting it (the guard is in `RedisApprovalStore.decide`, server-side) and would only make the queue lie about its own depth |
| **D**oS | Flooding `PATCH /status` to exhaust Redis with pending approvals | Bounded by the same rate-limit/idempotency controls as the gated endpoint itself; each `PendingApproval` is TTL-bounded (86400s) so abandoned records expire |

**DFD update:** adds `Operator (checker) → GET /api/v1/sepa-payments/approvals → Redis (approval:*)`
and `Operator (checker) → PATCH /api/v1/sepa-payments/approvals/{id} → Redis (approval:*)`
alongside the existing `PATCH /status` edge; the maker's retry reuses the existing DFD edge.
**Risk class:** integrity (segregation of duties) + confidentiality (approval record scope).
**Rollback:** `authz.four-eyes.enforce=false` (default) — the endpoint and store exist but do
not change any existing request's outcome until explicitly flipped.

## 5. Residual risks / assumptions

- **Idempotency-key required** — duplicate transfer on retry must be rejected.
- IBAN/sanctions screening expected upstream (sanctions-service) before release.
- **Four-eyes `PendingApproval` records are TTL-bounded (Redis), not a permanent audit
  trail** (ADR-0155) — a durable-audit requirement for "who approved what, forever" would
  need an additional store; not implemented in this PR.

## 5a. Return path (pacs.004) — STRIDE supplement

Introduced by ADR-0111: `POST /api/v1/sepa-payments/returns` receives inbound `pacs.004.001.09`
from clearing-simulator (cluster-internal, `ROLE_SERVICE`). New trust boundary:
`clearing-simulator → sepa-payment-service → transaction-service /reverse`.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | Rogue caller posts a forged pacs.004 to `/returns` | Endpoint requires `ROLE_SERVICE` (OIDC client-credentials); cluster-internal only (NetworkPolicy); clearing-simulator identity verified by OIDC CC token |
| **T**ampering | Malformed or XXE-injected pacs.004 XML | `Pacs004Reader` (openbank-libs-iso20022) parses only through the fleet-wide hardened `SecureXml` factory (openbank-libs-domain): DOCTYPE disallowed, external entities and DTDs off, secure processing on; `XxeRejectionTest` proves the refusal and the `xml-factory-hardened` gate forbids a raw JAXP factory anywhere in `src/main` |
| **R**epudiation | Denial of having processed a return | Every `/returns` invocation writes a `sepa.payment.returned` non-repudiation record into `sepa_payment_outbox` **in the same transaction as the `RETURNED` transition** (`SepaPaymentService.handlePaymentReturn` -> `SepaPaymentRepository.updateWithEvidence`), carrying the `OrgnlEndToEndId`, the pacs.004 reason code, the correlation id, whether the ledger reversal actually happened, and the **authenticated** actor — `SecurityContext.actorName`/`actorType`, derived server-side in `SepaPaymentResource`, never read from the pacs.004 body. The outbox dispatcher (`openbank.outbox.dispatch-enabled: true`) publishes it to `openbank.sepa.payment.events`, which openbank-audit-service already consumes into the append-only, hash-chained `audit_entries` store. Proved end to end by `SepaPaymentReturnAuditEvidenceIT` — real HTTP + real Postgres, row read back over an independent JDBC connection (issue #6056; before it, this row credited an `AuditService` present in no source file, and the service had no audit publisher of any kind) |
| **I**nfo disclosure | Return reason codes (AC04, AM09, etc.) visible to unauthorised parties | Reason codes and return details accessible to `ROLE_OPERATOR`/`ROLE_ADMIN` only; `ROLE_VIEWER` sees payment status (`RETURNED`) but not raw reason code |
| **D**oS | Replay of the same pacs.004 | `RETURNED` transition is idempotent — a second call with the same `OrgnlEndToEndId` returns 409 (already RETURNED), no double-reversal |
| **E**oP | Reversal credited to wrong account | `transaction-service /reverse` validates that the transaction being reversed is owned by the payment's `debtorAccountId`; cross-account reversals are rejected with 403 |

**Pending reversal (#20857, integrity and availability).** A replayed pacs.004 could
otherwise issue multiple reversal proposals or treat an unexecuted credit as a completed
refund. For a reversal, HTTP 202 takes precedence over any body. The client refuses to confirm
execution and the SEPA adapter stops automatic retries before returning an unresolved outcome.
The service account never supplies a staff approval. Preserve the original transaction and
idempotency key for reconciliation. The worker-thread integration test checks the number of
actual HTTP calls, including a contradictory `COMPLETED` body.

**DFD update:** adds `clearing-simulator → sepa-payment /returns → transaction-service /reverse` edge.
**Risk class:** integrity (money-path reversal) + availability (idempotency).
**Rollback:** revert the `/returns` commits, or revoke `ROLE_API` from the clearing-simulator
caller. There is **no** feature flag for this endpoint — see the 2026-09-03 change-log entry.

## 5b. Payment confirmation download (ADR-0248 #3) — STRIDE supplement

New outbound trust edge: `GET /api/v1/sepa-payments/{paymentId}/confirmation` (customer-facing
download action) → `sepa-payment-service` → `document-service` (`GET /api/v1/documents/templates`
+ `POST /api/v1/documents/templates/preview`, OIDC client-credentials, cluster-internal). Rendered
**synchronously, only on this explicit customer request** — no pre-generation on
`SepaPaymentStatusChangedEvent`, no new Kafka consumer, nothing persisted a second time anywhere:
the response bytes are read from document-service's non-persisting `preview` endpoint and streamed
straight back. Only meaningful for a `COMPLETED` payment; every other status is rejected with 409
before document-service is ever called.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than the payment's own owner downloads its confirmation | Same `@RolesAllowed("ROLE_VIEWER","ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")` + `@Authorize(action="sepaPayment.downloadConfirmation", resource="#paymentId")` as the existing `sepaPayment.read` endpoint; no new role is introduced |
| **T**ampering | The rendered document is altered in flight or a stale template is served | document-service call is OIDC client-credentials + cluster-internal only; `DocumentPreviewAdapter` resolves the template by `code` **and** requires `status == PUBLISHED` — a `DRAFT`/`RETIRED` body is never served |
| **R**epudiation | No record of who downloaded a confirmation | Same request-level audit trail as every other `sepaPayment.*` endpoint (`AuthorizeInterceptor` decision log); this ADR adds no new unaudited path |
| **I**nfo disclosure | Payment PII (IBANs, amount, counterparty name) sent to a third service | document-service already sits inside the same trust boundary as fraud-service/clearing-simulator (mTLS + OIDC CC, cluster-internal); the confirmation is the ONLY new data this service ever sends it, and nothing sent is persisted there — `preview` is non-persisting by construction, so document-service never becomes a second copy of the payment record |
| **D**oS | Flooding the download endpoint to exhaust document-service | No new rate-limit surface beyond the existing per-endpoint controls; a document-service fault or timeout fails the single request (502) and does not retry — no amplification |
| **E**oP | A non-COMPLETED payment's internal state leaks via a confirmation rendered too early | `PaymentConfirmationService` checks `status == COMPLETED` before ever calling `DocumentPreviewPort` — a `RECEIVED`/`VALIDATED`/`PROCESSING`/`REJECTED`/`RETURNED`/`CANCELLED` payment is rejected 409 with document-service never invoked |

**DFD update:** adds `sepa-payment-service → document-service (templates list + preview)` edge,
customer-facing-edge/operator-initiated only — no service-account/M2M caller is granted this action.
**Risk class:** confidentiality (payment data sent to a new outbound peer) + availability (a slow or
unreachable document-service fails only the download, never a payment transition — see §4/§5:
**payment execution, settlement, and status-transition logic are entirely unchanged** by this ADR).
**Rollback:** revert the endpoint + adapter commit; no DB schema change, no flag needed (the route
simply stops existing).

## 6. Change log

- **2026-12-27** — **psd2-service may initiate and read back its own payments (#15016).** `service-account-openbank-psd2` (`ROLE_API`) is granted create and read by name; no other `ROLE_API` holder gains anything. It acts for a PSU who approved the payment on their own device, so it may name any debtor account; that approval is checked in psd2-service, not here.
  - Ingress admits namespace `psd2`, where psd2-service runs. The policy above still decides what it may do. psd2-service's payment initiation is off by default.
  - `GET /api/v1/sepa-payments/third-party/{initiationId}` tells psd2-service alone whether an initiation already became a payment, and its id. It reveals no payment made under any other key.
  - Confinement: only under keys `psd2-payment:<uuid>`, a namespace refused to everybody else, and it reads only payments carrying such a key (`404` otherwise). Enforced in the resource as well as by the policy, so an advisory policy does not open the endpoint to other machines.
  - **Obligations of the caller**, met by psd2-service before it calls: the PSU owns the debtor account, and the stated account id, IBAN and name are that account's; its standing permits a debit; only the owner, an individual, pays, so accounts that need several signatures and delegates are refused; a single-use SCA is bound to amount, currency and payee. This rail screens the payment against the sanctions lists; it checks none of the above.
  - **Open:** Customer payment limits are not applied to third-party payments yet, neither here nor in psd2-service. Applying them is a precondition for enabling psd2-service's client.
  - An `UNKNOWN` initiation is not final, because a running submission can still commit: the caller repeats with the same key or waits, and never reports a refusal on it. It is not told why a payment was rejected.
  - Residual: a compromised psd2-service could initiate a payment nobody approved. Screening applies to it unchanged.
- **2026-12-03** — **Agent-origin reference on payments (ADR-0400 D7).** `initiationOrigin`
  (channel `MCP_PROPOSAL`, proposal id, MCP client id, mandate id + revision) is accepted on create
  only from the verified customer-edge workload; anyone else gets 403 before the Idempotency-Key is
  reserved. It is stored in five V15 columns with a CHECK and an immutability trigger, is part of the
  request fingerprint (same key + different origin = 409), and is published on the created and
  status-changed events in the same outbox transaction. Identifiers only.

- **2026-11-13** — **The fraud-scoring call carries the payee's account identifier (ADR-0377 D3).** `FraudScoringAdapter`/`FraudScoreClient` now send a typed `counterparty` (`scheme=IBAN`, the normalised creditor IBAN) on `POST /api/v1/fraud/score`, over the existing mutually-authenticated hop to fraud-service. The identifier is not logged by the caller: the value type redacts `toString()`. fraud-service keys it with HMAC and stores only the pseudonym (ADR-0377 D3). **STRIDE-I:** one additional field crosses an existing internal edge; no new external party, no new endpoint, no new credential or network path. Evidence: `FraudScoringAdapterTest`, the fraud consumer pact (replayed by fraud-service's `@PactFolder` provider classes, including the 401 no-identity interaction). Rollback: revert the PR.
- **2026-10-24** — **Screening, AML case severity and fraud verdict types come from `openbank-libs-fincrime` (ADR-0353, #13435/#13439).** The local copies of `ScreeningPolicy`, `ScreeningMatchStatus`, `ScreeningDecision`, `ScreeningRole`, `ScreeningResult`, the AML case risk level enum (now `AmlCaseSeverity`) and `FraudVerdict` are deleted; the rail uses the one shared definition its producers (sanctions, aml, fraud) also use. Decision logic, the 0.85 block threshold and both fail-closed wire mappings (unknown sanctions status ⇒ ESCALATED ⇒ BLOCK; unknown fraud verdict ⇒ UNKNOWN, never ALLOW) are unchanged — the adapters now call the shared parsers. No wire, DB or Pact change. Rollback: revert the PR.
- **2026-10-24** — **The pacs.008 now states its EPC payment type (#13663).** `SchemeGatewayAdapter` sets `CdtTrfTxInf/PmtTpInf/SvcLvl/Cd=SEPA` for every SEPA payment and adds `LclInstrm/Cd=INST` for `SCT_INST`, through an exhaustive `when` over `SepaPaymentType`. Before this the two types produced the same message, so nothing on the wire marked a payment as instant. **STRIDE-T (integrity of the scheme instruction):** a real CSM would have routed an SCT_INST as a plain SCT or rejected it. The block is checked by `Iso20022Validator` before submission against the [vendored pacs.008 XML schema](../../openbank-libs-iso20022/src/main/resources/iso20022/schemas/pacs.008.001.08.xsd), whose XML complex type PaymentTypeInformation28 admits it in the official position after `PmtId` (this is an XSD type, not a backend class), and `SchemeGatewaySimulatorIT` asserts the exact block the real adapter posts for each type. No new endpoint, caller, credential or network path. Rollback: revert the commit (the block disappears; the simulator accepts either shape).
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `sepa_payment_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-30** — Fraud verdict mapping (#4403 prerequisite, PR #11614). `FraudScoringAdapter.mapVerdict`
  folded any verdict outside `ALLOW | CHALLENGE | REVIEW | DECLINE` — including a blank one — into
  a non-synthetic `ALLOW`, so an unreadable answer from fraud-service was indistinguishable from a
  clean score at every layer that reads the outcome. `FraudVerdict.UNKNOWN` now names that case,
  counted apart from real and synthetic outcomes (`result="unrecognised"`) with the degraded gauge
  at 0, since the scorer was reachable. **No trust boundary, edge or privilege changed**; the
  verdict is still shadow-only, so payment decisions do not change. The log line records the event;
  the counter feeds `FraudScoringUnrecognisedVerdict`, which warns on an unreadable score.
  Mitigated by `FraudScoringAdapterTest` (an unrecognised and a blank verdict are `UNKNOWN`, never
  a clean `ALLOW`; red against the old mapper).
- **2026-09-27** — `ApprovalResource`'s body (limit clamping, null-body 400, unknown-id 404,
  checker id resolution from `SecurityIdentity`, self-approval propagation, wire DTOs) now
  delegates to shared `com.openbank.libs.approval.web.ApprovalEndpointSupport` (libs-runtime,
  issue #10915/#11031). Paths, status codes, JSON field names and `openapi.yaml` are unchanged,
  and the intentionally asymmetric role sets stay exactly as before — `listPending` stays
  `ROLE_OPERATOR`/`ROLE_ADMIN` only, `decide` additionally admits `ROLE_PAYMENTS` — only the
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

- **2026-09-14** — Return-evidence source revision (ADR-0306): SEPA lifecycle transitions increment
  persisted `aggregate_revision` under a row lock, and created, status and return outbox bodies
  carry that revision. The existing `sepa.payment.returned` evidence remains atomic with
  `RETURNED`; context-service reads only payment id, reason code, reversal outcome, revision and
  event time. Risk class = integrity and bounded confidentiality. `V9` is additive; rollback is to
  stop consuming the revision and leave the column in place, avoiding a destructive down migration.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or payment-control bypass: screening and SCA still run. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-20** — The `/returns` non-repudiation control now exists (issue #6056). It did not
  before: the R row of §5a credited an `AuditService` that is present in no source file in this
  repository, and `openbank-sepa-payment/src/main` contained no audit publisher of any kind. The
  two things that did happen — an application log line and the payment row's own status transition
  — are both written by the same code path whose behaviour a repudiation dispute puts in question,
  so neither could ever be evidence against it.
  - **What was built**: a `SepaPaymentReturnedEvent` (`sepa.payment.returned`) written into the
    existing transactional outbox in the SAME transaction as the `RETURNED` transition, so the
    record and the act commit together or neither does. It carries `OrgnlEndToEndId`, the pacs.004
    reason code, the correlation id, the measured `reversalPerformed` outcome, and the actor.
  - **Where the evidence lands**: `openbank.sepa.payment.events` -> openbank-audit-service's
    `AuditConsumer` -> the append-only, hash-chained `audit_entries` table. **Deliberately not**
    `com.openbank.libs.audit.AuditEventPublisher`: the only implementation of that interface in
    this repository is `LoggingAuditEventPublisher`, and a log line is not an evidentiary record.
    The field names match what `AuditConsumer` actually reads (`eventType`, `actorId`, `actorType`,
    `correlationId`, `occurredAt`, `sourceService`, `paymentId`), so the row is EVENT-attributed
    rather than landing on its `"unknown"` sentinels — `source_service` is chain-hashed into
    `record_hash`, so attribution cannot be corrected afterwards.
  - **Attribution is server-derived**, from `SecurityContext`, never from the request body. The
    pacs.004 carries no actor field and none is read from it; a record whose actor is supplied by
    the party whose action is in dispute is not a control.
  - **No new trust boundary, no new caller, no API change**: same endpoint, same role gate
    (`ROLE_API`/`ROLE_ADMIN`), same OPA action, same topic, same request and response bodies. The
    only new data on the wire is the evidence event itself, on an existing internal topic.
  - **Risk class**: accountability/evidence (DORA Art. 17 reconstruction). **Rollback**: revert the
    commit — the return path returns to transitioning with no record, i.e. the state this entry
    describes as the defect.

- **2026-08-19** — `ApprovalResource` served only `PATCH /{id}` (decide), so a
  `sepaPayment.transitionStatus` four-eyes decision parked at 202 was discoverable only by
  whoever had been handed its approval id out of band — the ceremony completed only if the two
  operators were already talking, and the 24h Redis TTL then expired the request silently
  otherwise (issue #5679, mirroring sanctions #3472). Added `GET /api/v1/sepa-payments/approvals`
  (§4a new I row); no new trust boundary crossed — same `RedisApprovalStore`, same role gate
  shape as the existing decide endpoint, additive-only OpenAPI change (1.6.0 -> 1.7.0, ADR-0048).
  Verified via `opa eval` that both `sepaPayment.approval.read` (generic `operator-read-any`) and
  the pre-existing `sepaPayment.approval.decide` (`role_action_matrix` + `operator-sepa-payment-write`)
  already resolve `allow=true` for `ROLE_OPERATOR` under this service's live policy bundle — no
  authorization gap, unlike the one #5679's balance-service slice found.
- **2026-08-17** — Recorded here only because #3931's threat-model-diff gate maps the whole
  `openbank-infra/gitops/components/payments/network-policies.yaml` file to every money-path
  service that lives in this directory, not to the specific block that changed. **No trust
  boundary of this service's own changed**: the diff adds a `lending` ingress peer to
  `transaction-service`'s block in that shared file only — this service's own ingress/egress
  rules are byte-identical before and after. See
  `docs/threat-models/openbank-transaction-service.md` §6 for the edge that actually changed.
- **2026-08-09** — Fraud shadow scoring's fallback is now observable (#4221). **No new trust
  boundary and no new caller**: the outbound edge to fraud-service (OIDC client-credentials + mTLS,
  cluster-internal, shadow) is the same edge, and the verdict is still *observed, never enforced* —
  the caller logs a non-ALLOW and proceeds identically either way. What changed is that a failure of
  that edge is no longer indistinguishable from a clean payment.
  - **The property at stake is detectability, not integrity.** `catch (Exception)` returned a
    synthetic ALLOW down the same silent branch a real ALLOW takes, so fraud scoring being wholly
    down and every payment being clean produced identical observable behaviour. A control nobody
    can see fail is a control nobody knows they have lost.
  - **Mitigation**: the synthetic answer is flagged on the outcome (`FraudScoreOutcome.synthetic`),
    counted, and exported as the `openbank_fraud_scoring_degraded` gauge, where **`-1` means never
    attempted** — deliberately distinct from a healthy `0`, because a counter that has never been
    incremented is not created at all and an alert on it matches nothing, forever.
  - **`Throwable`, not `Exception`**, and this is a real change in fault containment: a fault
    crossing into a rest-client or fault-tolerance interceptor can surface as an `Error`, which the
    previous `catch (Exception)` did not hold. An `Error` escaping here would propagate out of a
    path whose entire contract is that it cannot affect the payment. Verified against `origin/main`:
    a `NoClassDefFoundError` escapes the old catch and the containment test fails.
    `CancellationException` is rethrown — cancelling the caller's coroutine is not a fraud-service
    outage and must not be reported as one.
  - **Fail-open is retained deliberately.** Failing closed would stop payments on a money-path rail
    to protect a value nothing reads. Real enforcement is tracked separately (#4403); until then
    this service must not pretend to have a fraud control it does not have.
  - **Rollback**: revert the commit; the previous behaviour was a silent synthetic ALLOW.

- **2026-08-08** — ADR-0248 #3: payment confirmation download. New endpoint `GET
  /api/v1/sepa-payments/{paymentId}/confirmation`, new outbound trust edge to
  `document-service` (STRIDE supplement §5b). Strictly additive and read-only — no change to
  payment execution, settlement, or status-transition logic; `PaymentConfirmationService` only
  reads the payment's own already-persisted record via the existing `SepaPaymentUseCase.getPayment`
  and rejects (409) anything not `COMPLETED` before document-service is ever called. Rendered
  synchronously on customer request only, via document-service's existing non-persisting `preview`
  endpoint; nothing is cached or persisted a second time anywhere. Risk class = confidentiality
  (new outbound peer receiving payment data) + availability (a document-service fault fails only
  this one download, never a payment transition). Rollback: revert the endpoint + adapter commit.
- **2026-08-05** — Trust-boundary change (#3734): `operator-sepa-payment-write` now excludes `service-account-*` principals, and a new `prohibited` veto closes `sepaPayment.{transitionStatus, handleReturn, approval.decide}` to `service-account-openbank-edge` (the role_action_matrix grants those to ROLE_OPERATOR, which the edge service-account carries; matrix-allows does not consult the ext exclusion). The edge's verified legitimate access — `sepaPayment.{create, read}` via `service-sepa-payment-edge-m2m` (customer transfer initiation after the edge's own ownership guard + SCA gate, ADR-0021) — is preserved; clearing-simulator keeps `handleReturn` via the shared-client identity rule. Ext moved from generator heredoc to standalone `sepa_payment_rest_ext.rego` with an opa test suite.
- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. `Idempotency-Key` on createPayment. As in domestic-payment, the existing `require(idempotencyKey.isNotBlank())` could not run for an ABSENT header — this handler is `suspend`, so `null.isNotBlank()` threw NPE and the replay control answered 500 in exactly the case it existed for. A duplicate submission was never at risk (the store is only consulted with a real key), but the caller was told the server had broken when it had not. Now `require(!idempotencyKey.isNullOrBlank())`. No new caller or boundary. Rollback: revert.
- **2026-07-24** — Retire the legacy in-service orchestration; Temporal is the sole orchestrator
  (ADR-0120 Phase 6, issue #1917). `createPayment` no longer branches on `openbank.temporal.enabled`
  (removed) — it always dispatches `SepaPaymentWorkflow` (screening → shadow fraud scoring → scheme
  submission → settle). The in-service `applyScreening`/`scoreFraudShadow`/`submitToScheme`/
  `settleProcessingPayment` flow and its now-unused ports (screening/aml/fraud/scheme/settlement) are
  deleted; `persistTransition`, the pacs.004 return path (`reversalPort`), and the query/transition
  endpoints are unchanged. Worker registration is gated separately by `openbank.sepa.worker.enabled`
  (default true; `%test` false) so @QuarkusTest boot does not connect to an absent Temporal frontend;
  a test `WorkflowClientTestProducer` backs the CDI `WorkflowClient` with an in-process
  `TestWorkflowEnvironment`. **No new trust boundary or external caller** — the same screening/fraud/
  scheme/settlement steps now run inside Temporal activities (each already OIDC-bounded; mTLS is NOT deployed for service-to-service HTTP — the only PeerAuthentication/DestinationRule in the tree is `openbank-infra/k8s/base/istio.yaml`, which no ArgoCD application applies, #1914. Kafka mTLS is real and separate), with the
  workflow adding durable retries + reverse compensation. The prerequisite that the Temporal path was
  missing shadow fraud scoring was fixed first (#2068). Rollback: revert the commit (the flag +
  in-service flow return). Risk class = **availability/correctness** (durable orchestration replaces a
  best-effort in-process sequence); verified by a sandbox canary (worker registers + polls, real
  payments complete via Temporal end-to-end).
- **2026-05-30** — Added `sepa_payments_seq`, `sepa_payment_outbox_seq` (Hibernate fix). Additive
  DDL only — no new flow/surface/boundary. Risk class = **availability**, mitigated by
  the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`). Rollback: `DROP SEQUENCE`.
- **2026-06-11** — Added the `openbank.outbox.backlog` domain-metric gauge (ADR-0077 / ADR-0079):
  `SepaPaymentOutboxBacklogGauge` + `SepaPaymentOutboxRepository.countProcessable()`. Touches the new
  **I — information disclosure** (metric-cardinality) row above. No new endpoint, data flow, or trust
  boundary — read-only `count(PENDING+FAILED)` over the existing `sepa_payment_outbox` table, cached and
  sampled off the scrape thread; gauge labelled only by `service`. **Risk class = confidentiality**
  (label cardinality); mitigated by `SepaPaymentOutboxBacklogGaugeTest`. No DB change; rollback = revert
  the commit.
- **2026-06-17** — ADR-0084 fraud shadow scoring (observe-only). New outbound trust boundary:
  `sepa-payment → fraud-service (POST /api/v1/fraud/score, OIDC client-credentials)`.
  **Shadow = fail-open and never-enforce**: `SepaPaymentService.scoreFraudShadow()` wraps the call
  in `.onFailure().recoverWithItem {}` — any fault (timeout, circuit-open, 5xx) is swallowed; the
  payment outcome is unchanged. `FraudScoringAdapter` applies `@CircuitBreaker` (30% failure ratio,
  10-request window) + `@Timeout(3 s)`. No retry (avoid double-scoring on the same payment).
  **Risk class = availability** (fault in fraud-service cannot block a payment) and **confidentiality**
  (payment amount, debtor/creditor IBAN, currency sent to fraud-service; mitigated by mTLS +
  OIDC client-credentials for service-to-service authn; fraud-service is internal, cluster-only).
  **DFD update**: added `sepa-payment → fraud-service` edge (see §2). No DB schema change;
  rollback = revert adapter + port commits.
- **2026-09-03** — Doc correction, no behavior change: §5a and the 2026-06-24 entry both named
  `openbank.sepa.returns.enabled` as the rollback control for the pacs.004 return path, §5a adding
  that it is "off by default" and that "flag OFF = 404 on `/returns`". **No such property exists.**
  It occurs nowhere in the repository except this document
  (`git grep -l -F openbank.sepa.returns.enabled` returns only this file), and the endpoint reads
  no config at all: `SepaPaymentResource.handlePaymentReturn` is gated by
  `@RolesAllowed("ROLE_API", "ROLE_ADMIN")` plus `@Authorize(action = "sepaPayment.handleReturn")`
  and nothing else. The two real flags in this service are
  `openbank.sepa.scheme-submission.enabled` and `openbank.sepa.worker.enabled`; neither disables
  `/returns`.

  This one is not a renamed control, so unlike a wrong class name it changes what an operator can
  do: the documented rollback was **not executable**, and the stated default was backwards — the
  path has been on since it shipped, not off. What is actually available is a revert, or revoking
  `ROLE_API` from the clearing-simulator's client, which is coarser (that role admits other
  callers) and is why it is worth recording rather than silently swapping in. Adding a real flag is
  a code change and is deliberately not made here. Everything else the 2026-06-24 entry and §5a say
  about the trust boundary, the STRIDE rows and the idempotency posture is unaffected.

- **2026-06-24** — ADR-0111 R-transaction return path (pacs.004). New inbound trust boundary:
  `clearing-simulator → sepa-payment /returns → transaction-service /reverse`. STRIDE supplement
  added in §5a above. **Risk class = integrity + availability**. Rollback = revert, or revoke `ROLE_API` from the
  clearing-simulator caller (no feature flag exists — see the 2026-09-03 entry).
- **2026-06-23** — ADR-0104 D3: real ISO 20022 `pacs.008` scheme submission via `clearing-simulator`.
  New outbound trust boundary: `sepa-payment → clearing-simulator` (POST
  `/api/v1/clearing/credit-transfers`, pacs.008 XML; pacs.002 XML response; OIDC client-credentials).
  **Flag-gated** (`openbank.sepa.scheme-submission.enabled`, off by default). Fails **closed**: gateway
  unreachable → payment stays VALIDATED (never silently released). `ACSC` → PROCESSING, `RJCT` →
  REJECTED with mapped reason (`SepaRejectReason`). **New STRIDE row**: forged `pacs.002` ACSC from a
  rogue simulator → mitigated by cluster-internal isolation, OIDC CC identity check, schema validation.
  **Risk class = integrity** (scheme verdict gates money-in-flight state) and **confidentiality**
  (debtor/creditor IBAN, amount, BIC sent to simulator; mitigated by OIDC CC + cluster-only ingress).
  **DFD update**: added `clearing-simulator` edge (see §2). No DB schema change; rollback = flag OFF.
- **2026-07-05** — ADR-0122 Phase 2: `build.gradle.kts` now declares `openbank-libs-domain` +
  `openbank-libs-runtime` directly instead of the umbrella `openbank-libs` (which already re-exported
  both via `api()`). Pure Gradle dependency-graph change — no source import changed, no new transitive
  dependency introduced, no behavior change. Attack surface, trust boundaries, and STRIDE rows above are
  unaffected. No DB change; rollback = revert the commit.
- **2026-07-07** — ADR-0155 four-eyes enforcement pilot. New endpoint `PATCH
  /api/v1/sepa-payments/approvals/{id}` + ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`) (Redis-backed `ApprovalStore`) +
  `AuthorizeInterceptor` four-eyes gate (openbank-libs-runtime, shared, opt-in). New STRIDE
  supplement §4a. `authz.four-eyes.enforce` defaults `false` — no behavior change to any
  existing request in this PR; flipping it is a tracked follow-up. No DB schema change (Redis,
  TTL-bounded); rollback = revert the commit (or leave `authz.four-eyes.enforce=false`, its
  default).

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

- **2026-09-03** — **New outbound trust edge: `account-service` party lookup.** Added
  `AccountServiceClient.getById` (`GET /api/v1/accounts/{accountId}`) and wired `AmlCaseAdapter` to
  call it with an OIDC client-credentials token, so an AML case opened from a SEPA payment carries
  the debtor's *party* id rather than an account id — the SEPA rail's port of the domestic rail's
  #3274 fix (#8505). Risk class = **information disclosure** (account→party linkage now crosses a
  service boundary) and **availability** (a second synchronous dependency on the AML-case path).
  Mitigations already in the code: the call is bearer-authenticated per request; every failure path
  is caught and returns `null`, so a lookup outage degrades the case record rather than blocking the
  payment; and a 404 is deliberately not logged as a warning, so a missing account is not treated as
  an error. Correction to an earlier draft of this entry: the fallback is **not silent** — the
  adapter logs `aml.case.party_unresolved` with the payment and account ids before opening the case
  with the account id in `party_id`, so rows carrying the old shape are identifiable rather than
  indistinguishable. Residual: `null` still does not distinguish "no such account" from "lookup
  failed" at the *data* level, and the case row itself carries no marker of which branch produced
  it. Rollback: revert; the adapter's previous behaviour was to store the account id in `partyId`.

- **2026-09-20** — **No boundary change for this service.** Recorded because
  `openbank-infra/gitops/components/payments/payments-services.yaml` is a shared multi-service
  manifest and the threat-model gate attributes a Deployment/Rollout hunk in it to every money-path
  service whose name appears in the file, not to the workload the hunk actually sits in. The change
  in question belongs to the co-tenant **clearing-service** Rollout: a `LEDGER_SERVICE_URL` pointing
  at ledger-service's new mTLS listener, plus the client-certificate volume it needs. sepa-payment's
  own container spec, ports, identity, privilege, NetworkPolicy and rest-clients are byte-identical
  to `main`. **Risk class:** none — no surface, principal, action or data flow of this service is
  touched. Nothing to roll back here.

- **2026-09-20** — **New outbound edge: document-service over private-CA mTLS (8443).** `DocumentPreviewAdapter`
  now reaches `document-service.documents.svc:8443` with the client certificate `sepa-payment-internal-tls`
  (`%prod` TLS bucket `document-authority`, TLSv1.3). Previously `DOCUMENT_SERVICE_URL` was unset in
  gitops and the client dialled `localhost:8143` inside this pod, so the render path never left the
  process (#10383). No new inbound edge, no new principal, no money mutation: the call is a read of
  template metadata plus a preview render. **Risk class:** confidentiality of the rendered payment
  confirmation in transit, now protected by mutual TLS rather than plaintext. Rollback: drop
  `DOCUMENT_SERVICE_URL` and the `document-tls` volume.

- **2026-09-20** — **No boundary change for this service** (second shared-manifest attribution; see
  the entry above for the mechanism). This PR adds transaction-service's private-CA mTLS listener
  (8443) to the co-tenant transaction-service Rollout in
  `openbank-infra/gitops/components/payments/payments-services.yaml`, and the regenerated
  `network-policies.yaml` gains an `interest` + 8443 ingress rule scoped to
  `transaction-service-ingress-allow-list`. sepa-payment's own Rollout, ports, identity, privilege
  and rest-clients are byte-identical to `main`, and its own ingress allow-list is unchanged — the
  policy file is shared per component directory, not per workload. **Risk class:** none for this
  service. Nothing to roll back here.

- **2026-09-20** — **No boundary change for this service** (third shared-manifest attribution; see
  the entries above for the mechanism). This PR adds transaction-service's CLIENT certificate for
  its outbound fx-service call — a `fx-tls` volume and mount on the co-tenant transaction-service
  Rollout in `openbank-infra/gitops/components/payments/payments-services.yaml`, plus
  `FX_SERVICE_URL`. sepa-payment's own Rollout, ports, identity, privilege and rest-clients are
  byte-identical to `main`. **Risk class:** none for this service. Nothing to roll back here.
- **2026-09-21** — **Own machine identity for the settlement leg and reversal (#10486 batch 1).** `SettlementAdapter` and `ReversalAdapter` now resolve the NAMED oidc-client `m2m` (`@NamedOidcClient`), Keycloak client `openbank-sepa-payment` (`ROLE_API` only); transaction-service grants it `transaction.create` and `transaction.reverse` (`service-sepa-payment-transaction-write`). `transaction.reverse` stays four-eyes in transaction-service, unchanged. **Inbound:** `createPayment`'s RBAC widens to admit `ROLE_API` (RBAC runs before OPA), so standing-order-service's own identity can reach `sepaPayment.create`; OPA grants that action to `service-account-openbank-standing-order` by identity and denies every other `ROLE_API` holder (`sepa_payment_rest_ext_test.rego`). **STRIDE-E:** that widening is the new exposure — OPA is the whole control for ROLE_API callers on `createPayment`, which holds because `AUTHZ_ENFORCE` is `"true"` for sepa-payment (and transaction-service) in `payments-services.yaml`. **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/sepa-payment` (`client_secret`), projected by the `sepa-payment-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create` and `transaction.reverse`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-09-21** — **No boundary change for this service** (shared-manifest attribution). #10486 batch 2 adds an `OIDC_M2M_CLIENT_SECRET` env ref to the co-tenant transaction-service, domestic-payment, sepa-instant, settlement-service and swift-service Rollouts in `openbank-infra/gitops/components/payments/payments-services.yaml` and restamps the transaction policy checksum. sepa-payment's own Rollout, identity, rest-clients and OPA grants are byte-identical to batch 1. **Risk class:** none for this service. Nothing to roll back here.
- **2026-09-21** — **AML case open moves to the service's own machine identity (#10486 batch 3).** `AmlServiceClient` (`POST /api/v1/aml/cases`) now mints its bearer from the NAMED oidc-client `m2m` the service already has for its money-path booking, Keycloak client `openbank-sepa-payment` (`ROLE_API` only), instead of the shared `openbank-services` client. aml-service admits it by identity: `@RolesAllowed` on `createCase` gains `ROLE_API`, `@Authorize("amlCase.create")` is added with the rego rule `service-aml-case-create-m2m`, and because aml-service runs `AUTHZ_ENFORCE=false` a Kotlin check (`requireNamedMachineCaller`) refuses any ROLE_API-only caller not on its four-principal list. **STRIDE-S/E:** no new credential; the existing `m2m` secret now also reaches `amlCase.create` and nothing else new. **Repudiation improves:** a referred case now names this service. **Availability:** unchanged path; if the named client were missing the call would fail and the screening gate's existing failure handling applies, exactly as for a shared-client outage. Rollback: revert the commit (the client returns to the shared token).
- **2026-09-21** — **No boundary change for this service** (shared-manifest attribution). #10486 batch 5 restamps the transaction-service policy checksum in `openbank-infra/gitops/components/payments/payments-services.yaml` after adding a transaction read rule for party-service. sepa-payment's Rollout, identity, rest-clients and OPA grants are unchanged. Nothing to roll back here.
- **2026-09-21** — **No boundary change for this service** (shared-manifest attribution). #10486 batch 6 restamps the card-issuance policy checksum in `openbank-infra/gitops/components/payments/payments-services.yaml` after adding two card read rules. sepa-payment's Rollout, identity, rest-clients and OPA grants are unchanged. Nothing to roll back here.
- **2026-09-21** — **No grant for mcp-service's payment confirmation (#10486 batch 7), plus shared-manifest attribution.** mcp-service's `SepaPaymentServiceClient` now presents `service-account-openbank-mcp` (`ROLE_API` only) instead of the shared client. sepa-payment deliberately grants it nothing and its RBAC is unchanged: the MCP tool behind it (`get_payment_confirmation`, `query.payment_confirmation.readonly`) is held by no charter, so the call was already refused at the MCP gate. The same PR restamps the sepa-instant and transaction policy checksums in `payments-services.yaml`. sepa-payment's own Rollout, identity and OPA grants are unchanged. Nothing to roll back here.
- **2026-09-26** — **Idempotency-Key bound to a request fingerprint on `POST /api/v1/sepa-payments` (#10945).** **Tampering / repudiation:** previously the same `Idempotency-Key` with a DIFFERENT body replayed the first request's response, so a second, different payment was answered as the first and silently never happened. Now the resource fingerprints method + path + the canonicalised DTO (`RequestFingerprints`, libs #10922) and claims the key ATOMICALLY (`IdempotencyStore.reserve`) before the use case runs: a different request under the key answers **409 `IDEMPOTENCY_KEY_REUSED`**, the same request still in flight **409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`**, and a failed create releases the claim so a retry can run. Because the Redis record expires (24 h) while the UNIQUE `idempotency_key` row does not, migration V12 adds nullable `sepa_payments.request_hash`, written on create; `SepaPaymentService` refuses a key whose stored hash differs (409), so the check survives Redis expiry or eviction. **Residual window:** Redis records and payment rows written before this deploy have no fingerprint and keep replaying by key alone (Redis for one TTL; legacy rows indefinitely). No new endpoint, caller, privilege or event. Rollback: revert the code, then `ALTER TABLE sepa_payments DROP COLUMN request_hash` (see V12 header).
- **2026-09-27** — **Exception-mapper consolidation (#10911/#11059 phase 3, money-path), no wire
  change.** SepaPaymentNotFoundMapper/InvalidSepaPaymentStateTransitionMapper — deleted: no
  declaration remains (both names still appear in comments elsewhere, e.g.
  `SepaPaymentService.kt`, which document the deletion rather than contradict it).
  `SepaPaymentNotFoundException`/`InvalidSepaPaymentStateTransitionException` now extend
  `com.openbank.libs.domain.error.ResourceNotFoundException`/`ResourceConflictException`, handled
  by libs-runtime's `ResourceNotFoundExceptionMapper`/`ResourceConflictExceptionMapper` (added,
  unused, by #10923). Both already used the base's default codes (`NOT_FOUND`/`CONFLICT`), so
  status, `code` and `message` are byte-identical to the deleted mappers' output — verified by
  `SepaPaymentExceptionMapperEquivalenceTest`. Only `traceId`'s source changes (`Ids.randomId()` →
  the correlation MDC), which #10911 phase 1 established is not part of the wire contract. No
  other mapper in this file (`PaymentNotCompletedMapper`, `DocumentTemplateUnavailableMapper`)
  is touched. **Risk class:** none — response-plumbing de-duplication only; the payment workflow,
  reversal port and Temporal orchestration are untouched. Rollback: restore the deleted mapper
  classes and revert the exception base classes.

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
- **2026-10-01** — **Idempotency keys scoped per service and caller.** The create endpoint now
  claims its `Idempotency-Key` through `IdempotencyScope("sepa-payment", <authenticated principal>)`, so
  the Redis record lives under `idempotency:v2:sepa-payment:<sha256(principal)>:<key>`: the same key sent
  by another principal, or reaching another service on a shared Redis, is a different key and never
  replays this caller's stored response. The key is validated (1-128 chars of `[A-Za-z0-9._:-]`,
  otherwise 400); a record without a fingerprint or with an undecodable status is never replayed;
  a response above `openbank.idempotency.max-response-bytes` is not stored and a retry answers 409.
  During the deploy window a same-fingerprint request still in flight under the previous unscoped
  key answers 409 IN_PROGRESS, and a completed one answers 409 rather than replaying it. No new
  endpoint, caller, privilege or event. Rollback: revert (records under the scoped keys expire
  within the 24 h record TTL).
- **2026-10-02** — **Inbound amount and currency validated as kernel `Money` before the
  Idempotency-Key is reserved (#11813).** `POST /api/v1/sepa-payments` now builds a kernel `Money`
  from `amount` + `currency` at the API boundary; `SepaPayment` and `CreateSepaPaymentCommand` carry
  `Money`. **Tampering / input validation:** an amount that would need rounding to fit the
  currency (e.g. `1.005 EUR`, `1.5 JPY`) or a currency that is not an ISO 4217 code with a minor
  unit (`XYZ`, blank, `XAU`) was previously accepted and persisted; it now answers **400
  `AMOUNT_SCALE_EXCEEDED`** / **`CURRENCY_UNSUPPORTED`** before any idempotency record, row, outbox
  event or downstream call exists. The refusal body names the field, never the rejected value. Valid
  input is persisted byte-identically; amounts read back are serialised at the currency's scale
  (`250.00` instead of the column's `250.000000`), numerically equal. **Residual:** a legacy row
  already holding an over-scale amount or unknown currency now fails to load (500 naming the row)
  instead of being served; the PR body carries the SQL count to run before deploy. No new endpoint,
  caller, privilege or event. Rollback: revert the commit.
- **2026-09-13** — **Settlement audit edge in the shared payments manifest.**
  The settlement producer now publishes state events using its own Kafka identity and
  topic ACL. The shared `payments-services.yaml` also holds this service's workload; a
  parsed resource comparison confirms that only the settlement Rollout changes. This
  service receives no new credential mount, Kafka grant, ingress or environment value.
  The added event exposes settlement account identifiers and amounts to the audit
  consumer, as assessed in [the settlement threat model](openbank-settlement-service.md).
  A broker acknowledgement does not establish payment finality or audit persistence;
  upstream payment status must continue to follow the existing settlement protocol.
  Rollback removes the settlement relay configuration while retaining its pending outbox
  rows for recovery; no payment-service schema rollback is required.
- **2026-10-03** — **The existing inbound `Money` check now uses the kernel parser (#11870).**
  `POST /api/v1/sepa-payments` still constructs `Money` before reserving the idempotency key;
  `Money.parseInbound` replaces the former service-local amount/currency validator and
  `InvalidMoneyExceptionMapper` replaces its `ValidationFailure` rendering. The same authenticated
  caller, endpoint, amount/currency fields, downstream edges and persistence boundary remain.
  **Tampering / input validation:** over-scale amounts and unsupported currencies still fail with
  HTTP 400 and the same machine-readable codes and field names; out-of-range amounts now include
  `VALIDATION_ERROR` on the violation as well. Error titles and messages change, but the rejected
  value is not echoed. `SepaPaymentMoneyBoundaryIT` pins the stable problem fields for all three
  refusals and the no-idempotency-record outcome. **Residual risk:** a client that compares human
  error prose could observe a change despite the stable codes; no new privilege or data-flow risk
  is introduced. Rollback: revert this parser substitution and keep the service-local validator.
- **2026-10-03** — **Submissions refused unless the currency is EUR (#11931).** SEPA Credit Transfer
  is a euro-only scheme, yet `POST /api/v1/sepa-payments` accepted any currency kernel `Money` could
  hold (`USD`, `CZK`, `GBP` were 201, screened, persisted, emitted and handed to the scheme gateway
  as a pacs.008 the scheme cannot settle). **Tampering / input validation:** the request DTO now
  passes the parsed amount through `SctSchemeRules.requireSchemeCurrency` right after
  `Money.parseInbound`, so a non-EUR currency answers **400 `CURRENCY_NOT_ALLOWED`** (service-owned
  ADR-0326 code, VALIDATION category, same code and title as sepa-instant; rendered by libs-runtime
  `DomainExceptionMapper`) before the Idempotency-Key is reserved and before any screening call,
  row, outbox event or downstream call exists. The violation names `currency`, never the rejected
  value. EUR (any case) is unchanged. The standing-order executor reaches the same REST boundary, so
  a non-EUR `SEPA_CREDIT` standing order now fails its execution with this 400 instead of creating
  an unsettleable payment. Sandbox data re-checked read-only before the change: 20 rows, all EUR, so
  no stored row is affected. No new endpoint, caller, privilege or event. Rollback: revert the
  commit.

## 2026-10-04 — Staged Envoy Gateway public edge (ADR-0324 Phase 4)

The `payments-api` HTTPRoute stages `/api/v1/sepa-payments` beside the existing nginx
Ingress. The generated `sepa-payment-ingress-allow-list` admits `envoy-gateway-system` on
TCP 8115 while retaining the nginx peer. DNS has not moved, so this change adds an internal
proxy peer now; the public route changes only in the coordinated cutover. Service-side OIDC,
OPA, idempotency, SCA and payment controls remain the authority for initiation.

**D1 residual risk at cutover:** the nginx per-client-IP concurrency cap of ten has no
Envoy Gateway equivalent. A 20/s per-client request limit, the route's per-backend circuit
breaker and the separately staged listener-wide connection limit bound load, but a client
holding slow connections can consume more than ten and reduce capacity for other payment
initiators. Verify the listener policy, unauthenticated 401 and rate-limit 429 on the
Gateway address before DNS moves. Roll back DNS for all four `api.open-bank.tech` routes
together; the nginx Ingress and network allowance remain through Phase 5.

- **2026-10-04** — **AML outbound mTLS boundary (#12106).** The production AML REST client in `sepa-payment` now selects
  the named `aml-authority` TLS bucket: it presents a client certificate, trusts the AML
  private CA and uses TLS 1.3 to the client-authenticated AML listener on port 8443.
  The deployment changes the client's URL and mounts the certificate material; dev and
  test HTTP fixtures retain their old transport. **STRIDE-S/T/I:** the TLS handshake
  authenticates the caller and server and protects requests and responses in transit;
  a missing, expired or wrong-CA certificate must fail the connection rather than fall
  back to plaintext. **Residual boundary:** AML keeps HTTP 8117 for readiness, Admin UI discovery and
  the security scanner. Its opt-in per-port NetworkPolicy admits migrated caller
  namespaces only on 8443; Admin UI and the scanner still reach 8117, and same-namespace
  traffic remains permitted. This enforces the migrated cross-namespace path but does
  not make every AML HTTP access mTLS. A successful readiness probe or local HTTP test
  therefore does not prove the production handshake.
  Rollout verification must exercise this caller against 8443 with valid and invalid
  client certificates and check that failures do not reroute to HTTP. Rollback restores
  the previous client URL/configuration while the AML listener remains available.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-22** — **Transaction-service edge moved to the generated client; bookings bound to the request (#13224, #13217, #13225).** `SettlementAdapter` and `ReversalAdapter` call transaction-service through the shared `TransactionClient` facade over the generated `TransactionsApi` (ADR-0319). **Spoofing:** the bearer is no longer minted by hand. `TransactionServiceClient` carries `@OidcClientFilter("m2m")`, so it is the same named Keycloak client `openbank-sepa-payment` with the same grants (`transaction.create`, `transaction.reverse`). `SepaTransactionClientWorkerThreadIT` proves that the m2m bearer reaches the wire from a non-Vert.x thread through the activity wrapper. **Tampering / repudiation:** settlement is confirmed only by HTTP 201 with a COMPLETED transaction whose type, source account, amount, currency, rail and instruction type match the request. A COMPLETED answer for a different booking no longer marks the payment COMPLETED. A 409 used to read as "already booked" for settlement and reversal; it is now a concurrent-state conflict and proves nothing. An unproven reversal leaves a durable unresolved return intent; it does not emit terminal return evidence. Uncertain completions (unreadable, non-final, 5xx) retry under the same idempotency key and never produce a second booking. **Availability:** the request now sends `instructionType = ONE_OFF`. The scheme name it sent before is rejected 400 by the provider's strict enum parsing. No new endpoint, caller, privilege, credential or event. Rollback: revert the commit.


## Durable return intent and reconciliation (#13623)

**Tampering / repudiation:** a short database transaction records the first return receipt,
original transaction identity when known, reason and server-derived actor/correlation before an
outbound reversal. General aggregate writes cannot replace that metadata or clear a pending
intent. No database lock is held across the network call. Only a proven completed reversal with
a distinct transaction identity may atomically mark RETURNED, resolve the intent and write status and return-evidence
outbox messages. A failed evidence insert rolls back all of those local writes; retry
uses the same `sepa-reversal-<payment-id>` key. A late validated settlement completion may attach
the first missing original identity while preserving the pending intent. Conflicting identities
or terminal transitions are refused; compatible repeated completions emit no duplicate event.

**Availability / recovery:** 409 and 503 do not prove that no ledger credit occurred. A missing
original identity remains unresolved rather than authorising a fresh booking. Refund age is
measured from the immutable receipt independently of payment creation and outbound booking.
Attempt counters use bounded rail/outcome labels, no account, payment, key or exception text.
SCT uses SEPA_CT and SCT_INST uses SEPA_INST with ONE_OFF instruction type. An old-key response
whose rail does not match the original request remains a mismatch: no key rotation or historical
rewrite is authorised.

**Residual risk and proof limits:** local HTTP/PostgreSQL return tests use a test reversal port;
they do not establish a live ledger reversal. Historical RETURNED rows are not backfilled as
proven refunds. There is no new operator API, read-only transaction lookup by key, recovery
scheduler, outbound booking-age clock or approved SLA/alert threshold in this change. Without
an approved reconciliation read path, operator recovery stays blocked. Existing authentication,
M2M privileges and review requirements remain in force. Retain intent data during application rollback; reconcile/export pending intents before the
destructive schema downgrade using the migration's documented reverse SQL.


Booking observability (#13623): an entity-only first-due marker commits with accepted PROCESSING before provider IO. Only the validated completion port records proof in the locked lifecycle/outbox transaction. Generic writes preserve pending evidence; nullable historical coverage is reported separately and never suppresses tracked pending age. This does not authorize retries, reconciliation actions, SLA policy or a transaction lookup API.

## Unsettled-booking alerts and settlement re-drive (#13623)

**Change.** `SepaPaymentBookingUnsettled` (open outbound booking clock > 30m) and `SepaPaymentRefundUnsettled`
(unproven return > 1h) page on the two durable clocks; runbook `docs/runbooks/0032-payment-rail-unsettled-booking.md`.
`submitToScheme` now re-enters for a PROCESSING payment whose booking clock is open and calls settlement again.

**STRIDE.**
- *Tampering / double booking:* the re-drive reuses `sepa-settlement-<paymentId>`; transaction-service dedups on
  the key alone and replays the stored answer, so a re-drive can complete a booking but never create a second one.
  Completion still requires the strict request/response match and the locked completion write.
- *Elevation (booking an unaccepted payment):* re-entry is gated on the durable first-due marker, which only the
  accepted VALIDATED -> PROCESSING write sets. A PROCESSING row reached by a generic status write or a legacy row
  has no marker and is never settled. The scheme is never resubmitted on re-entry.
- *Repudiation:* re-drive is a Temporal reset by an operator with `--reason`, recorded in workflow history; the
  reversal re-drive goes through the existing `sepaPayment.handleReturn` authorization and keeps the original
  server-derived actor/correlation on the intent.
- *Denial of service / silent loss:* the previously unwatched holds now page. A cold pod reads NaN and a stopped
  sweep is caught by `WorkflowLivenessStale`, so neither silences the alert by reading zero.
- *Information disclosure:* alert labels are `rail`/`service`/`severity` only; no payment, account or key.

- *Tampering (value date drift):* the request's value date is pinned to the durable acceptance instant, so a
  re-drive days later sends the identical request. transaction-service answers a known key from the stored row
  and ignores the body, so nothing fingerprints it today; the pin keeps that true if it ever does.
- *Automatic re-settlement:* because `submitToScheme` re-enters for a held payment, ANY Temporal retry of that
  activity (3 attempts within 10 minutes) re-settles on its own. Accepted on the same grounds as the operator
  re-drive: same key, same request, and only the locked completion write may close the clock. A real-DB IT
  (`SepaSettlementRedriveIT`) runs two re-drives concurrently and asserts one proof and one COMPLETED event.

**Residual.** No retry beyond the workflow's own 3 attempts for a held booking, and none for a return (deterministic answers would replay anyway); no
in-band "mark reconciled" after an out-of-band correction, so such a payment is silenced with a ticket, never by
writing `booking_proven_at`. The pacs.008 now carries the EPC payment type (`PmtTpInf/SvcLvl/Cd=SEPA`, plus
`LclInstrm/Cd=INST` for SCT_INST), so the wire no longer presents an instant payment as a plain SCT; see the 2026-10-24
change-log entry.

- **2026-11-01 — Shared unsettled-outcome vocabulary (#13669).** The five shared `outcome` label values of `openbank_payment_unsettled_total` (`mismatch`, `failed-replay`, `conflict`, `unexpected-status`, `transport-error`) now come from one `UnsettledOutcome` type in `openbank-client-transaction` instead of a per-service copy. **Threats addressed:** *repudiation / silent loss of alerting* — two copies of a closed label set could drift, renaming a series an alert selects on so the alert reads zero while bookings fail; one definition removes that drift path. Wire values are byte-identical, pinned by literal-label tests in the client module and the service. No behaviour, endpoint, permission, retry or data change; no new labels and no payment identities in labels. Rollback: revert the refactor; the series names do not change either way.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.


## 2026-12-10 — ADR-0355 candidate worker recovery

A Ready candidate pod with no server-side workflow or activity poller is unavailable for payment execution. A reviewed pod-template recovery annotation creates a replacement candidate process with the same immutable image digest and build identity. It changes no selector, endpoint, credential, network edge, schema, routing, dispatch or API Rollout state, and leaves the legacy worker untouched. Acceptance requires both candidate pollers before any separately authorized ramp; otherwise routing remains unchanged. Residual risk: the SDK reconnect root cause remains unconfirmed, so replacement is bounded recovery rather than a claimed permanent reconnect fix.

## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For sepa-payment this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied payment-rail references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-17 — Retire the redundant NGINX public API ingress path

The public API host is now served only through the shared Envoy Gateway HTTPRoute; this service's NGINX Ingress and its `ingress-nginx` namespace peer in the `sepa-payment`-ingress-allow-list NetworkPolicy are removed. This narrows the trust boundary: one fewer namespace can reach the service port, and the Gateway path keeps the same TLS, authentication and OPA authorization controls, which are enforced in the service and not at the edge. No new inbound or outbound call, credential, role, topic or API listener is introduced.

Residual risk: the per-client connection cap that NGINX applied (`limit-connections`) has no Envoy Gateway equivalent, so only the per-client request rate limit remains at the edge. Rollback is a revert of the change, which restores the Ingress and the policy peer; it does not by itself restore DNS.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

## 2026-12-19 — Activity continuations stay on the safe Vert.x context (#18759)

- **Denial of service / tampering:** after a scheme or transaction-service answer that completed on
  another thread, the scheme-submission activity could resume off its Vert.x context, and the write that
  followed was refused. The payment then stayed `VALIDATED` although the scheme had accepted it, or
  `PROCESSING` although the booking was complete. Continuations now return to the context, so the same
  attempt records the answer. The current REST clients did not trigger this in tests, because their own
  context accepts the write; the change removes the dependence on that.
- **A second submission is prevented separately:** a failed write or a stopped worker after an acceptance no
  longer leads to another pacs.008. See "One submission per payment" below.
- No new caller, endpoint, credential or privilege.

## 2026-12-19 — One submission per payment (#19423)

- **Tampering / repudiation:** a payment could reach the scheme twice. A failed write after an acceptance, a
  stopped worker or an overlapping attempt left the row `VALIDATED`, and the next attempt submitted again.
  Within one attempt, the gateway client's own `@Retry` sent the request again after its 5 second `@Timeout`,
  a reset or an HTTP error. The activity now commits a claim
  (`scheme_dispatched_at`) by one conditional UPDATE before the call. Only its winner submits, and only proof
  that nothing left (no connection, no service token, open circuit breaker) clears it. A timeout, a reset, an
  HTTP error, an answer without a final status and a cancelled attempt keep it.
- **The gateway client's retry:** `@Retry` now repeats only an attempt that sent nothing. A call that timed out
  while it still waited for a service token is closed, so it cannot send later, after the claim is cleared.
- **AML evidence:** a cancelled party lookup is passed on and no longer read as an unresolved party, which
  could open a case with the account id in place of the party id.
- **Recovery without a second submission:** the scheme's answer is stored on its own before the lifecycle
  write. If that write fails, the next attempt finishes the payment from the stored answer, value-dated from
  the submission.
- **Repudiation towards the customer:** under the aggregate's row lock, a payment that may have been sent can
  be rejected only on the scheme's rejection and cannot be cancelled. A database CHECK holds the same rule
  against a pod of an earlier release. A `PROCESSING` payment can no longer be rejected either, because the
  scheme accepted it.
- **Elevation of privilege:** no new caller, endpoint, credential or role. Clearing a claim or recording an
  answer by hand is a four-eyes database change in runbook 0032, with no API.
- **Residual risks:**
  - If the process stops between the scheme's answer and the first write, or both writes fail, the answer is
    lost. The payment is then held for an operator, because the scheme offers no query for a credit transfer.
  - A release without the marker does not honour it. Runbook 0032 therefore switches submission off before the
    first deployment and before a rollback, and waits until no pod can submit. If that step is skipped, a
    second submission is possible while both releases run.
  - A payment validated before this release has no proof either way. It is never submitted automatically.
    Only a payment validated while submission was provably off may be released without the scheme's evidence.
  - An operator with database write access who records a wrong answer can cause a second submission or a
    missing debit. The control is the second person and the scheme's evidence on the ticket.

## 2026-12-24 — Check debtor standing before submission (ADR-0374, #15724)

- **Tampering / elevation of privilege:** every attempt reads the debtor account's `standing.mayDebit` from
  account-service right before the claim. `false` rejects the payment before anything is sent. The answer is
  never stored or reused, so a payment that waited is checked when it is sent.
- **Fail closed:** an account that is not `ACTIVE` or does not exist is refused. An error, a timeout, a missing
  `standing` and a standing that account-service could not establish are no answer: the attempt is repeated for
  about 7 minutes, then the payment is rejected as a technical failure. It is never sent without an answer.
- **Repudiation:** a payment that may have been sent is not checked, and the refusal is written under the row
  lock, where a claim made meanwhile refuses it. A check can therefore not turn a sent payment into a failed one.
- **Information disclosure:** the rail does not log or store why an account may not be debited. The event
  carries no reason, the metric only the rail and the outcome. The customer edge reads the neutral `DECLINED`
  for every reason the customer cannot act on, and never a detail. The notice sent
  to the owner of the debtor account after a rejection at submission takes its text from the same property, a
  closed list of sentences, and names no control. A closed payee account is shown only on the scheme's own
  answer: staff cannot record that reason, and `ACCOUNT_CLOSED`, which does not name the account, is withheld.
  No notice is sent for `SANCTIONS_HIT` or `AML_HOLD`, also when staff rejected the payment while it waited.
- **Denial of service:** an account-service outage of more than about 7 minutes rejects the payments that reach
  submission during it; `SepaDebtorStandingUnavailable` and `SepaDebtorStandingGivenUp` alert. No worker thread
  is held between attempts. The notice has a Temporal run and a queue of its own, repeats at most
  every 5 minutes for 7 days, and never holds up a payment. A send the broker refuses is repeated, and
  `SepaRejectionNoticeFailing` and `SepaRejectionNoticeNotScheduled` report notices that do not go out. A payment that no
  worker finished stays unsent, and `SepaPaymentNotSubmitted` reports it.
- **Access:** the existing account read, machine identity (`service-account-openbank-services`, `account.read`)
  and network path. The service may now also write to `openbank.notification.requests`, where it can ask for
  a notice to any party. Requests are deduplicated by payment id.
- **Residual risks:** a change between the check and the claim, or one that has not reached account-service yet,
  is not seen. The check relies on account-service: a wrong `mayDebit=true` is not caught here.

## 2026-12-22 — MCP payment-confirmation URL opens a platform ingress peer

`mcp-service` now declares `QUARKUS_REST_CLIENT_SEPA_PAYMENT_SERVICE_URL` as
`http://sepa-payment.payments.svc:8115`. The derived `sepa-payment-ingress-allow-list`
therefore admits the `platform` namespace, the same namespace-selector shape already used
for `customer-edge`. This is a reachability change only. `get_payment_confirmation` stays
refused at the MCP gate because no charter holds `query.payment_confirmation.readonly`,
and sepa-payment still grants `service-account-openbank-mcp` nothing. No new credential,
role, endpoint, or write path. **Residual risk:** sepa-payment has no private-CA mTLS
listener, so this hop is in-cluster plaintext HTTP, the same shape as the existing
`customer-edge` caller. The new edge is declared as V9.1 debt in
`.github/asvs-l3-baseline.txt`. Retiring it means adding an 8443 client-auth listener and
moving this URL onto it. Rollback: revert the URL and regenerate the NetworkPolicy.

## 2026-12-30 — Independent review of staff instructions and pending status changes (#20857, ADR-0224)

**Trust boundary.** A staff operator or an MCP client may prepare a draft. The console sends the staff token
to the service. Each route retains its native role gate and authorization action. The service owns the maker,
the immutable instruction binding, and the final checker comparison. The operator session authority can
narrow access. The service does not trust an actor, role, signer or caller-supplied exemption.

- **Spoofing and elevation.** `POST /api/v1/sepa-payments/operator-proposals` creates a short-lived approval under
  `operator.sepaPayment.create`. Both the maker and checker must present a verified human staff token,
  a second factor and one verified person claim. The checker reads the reference at `GET /api/v1/sepa-payments/operator-proposals/{id}`.
  A second account for the same person cannot inspect or decide. Confirming a maker draft does not count
  as a second person's vote.
- **Tampering and replay.** For `POST /api/v1/sepa-payments/operator-proposals/{id}/decision` the checker independently
  supplies the full instruction from an original business record. A service-computed canonical fingerprint
  binds the rail and every typed field. Only a matching live proposal permits an atomic pending-to-terminal
  decision. The generic approval handler rejects the isolated operator action. Neither this proposal nor
  its approval ID authorizes the ordinary create API.
- **Payment release.** A positive disposition waits for a separate, single-use transaction signature.
  This surface has no route to sign, debit, book, dispatch or retry execution. A generic step-up or payee
  verification cannot authorize a transfer. Every disposition returns `released=false`.
- **Ordinary status changes.** `GET` and `PATCH` under `/approvals/{id}/review` cover
  `sepaPayment.transitionStatus` alone. A human independent of the maker rechecks the exact stored
  action, creation time, request fingerprint and complete evidence. Missing, stale, redacted, wrong-rail
  or already decided records are refused. Recording a vote leaves the original transition with the maker.
- **Disclosure and denial of service.** Account and beneficiary fields stay out of the approval summary.
  Treat the order digest and staff identifiers as sensitive. The checker must review the original instruction
  on a trusted channel. The store caps pending work per maker and action and applies a 15-minute expiry.
  A timed-out request may still have parked a proposal. Reconcile against the service before another attempt.

- Redis records the verified maker person with the pending order. Expiry is service-owned. A missing
  binding or an unavailable store stops the decision. Deploy the proposal-specific decision guard on every
  replica before exposing the routes. Drain active orders before rolling back the guard.

Evidence is in `OperatorPaymentSupportTest` and this service's `OperatorPaymentResourceTest`.

## 2026-12-31 — A payment stores its creator (#15724, ADR-0374)

- **Spoofing:** the payment stores the login account that created it and the person behind it. Both come from the
  verified token; no request field or header names them. An ambiguous person claim counts as none.
- **Tampering:** both values are written once, with the payment. A database trigger refuses a later change.
- **Elevation of privilege:** the values are for the decision on a held payment, in which its creator takes no part.
  A payment without a stored creator stays without one: there is no backfill.
- **Information disclosure:** no event, log line or API response carries the two values.
- No new caller, endpoint or privilege.

Tests: `PaymentInitiatorsTest`, `SepaPaymentMapperTest` and `SepaPaymentInitiatorIT` on the stored row. Rollback: the
previous image; the two nullable columns and the trigger can stay.

## 2027-01-01 — The status HELD (#15724, ADR-0374)

A payment can carry the status `HELD`: parked before it is sent, with the time in `held_at`. This change
adds the status, its column and its rules. Nothing writes the status yet.

- **Tampering / elevation:** the operator status endpoint can neither set nor end a hold; both requests
  answer 409, whatever the role. `HELD` leads only to `VALIDATED` or `REJECTED`.
- **Payment sent without a marker:** a payment that leaves a hold as `VALIDATED` gets the same dispatch
  tracking as one that comes from `RECEIVED`, so the single-submission rule (#19423) covers it.
- **Information disclosure:** the customer edge and psd2-service read `RECEIVED` in place of `HELD`. Staff
  read the real status.
- **Availability:** a release that does not know `HELD` cannot read such a row. Nothing may write the status
  until every pod runs a release that knows it, and a rollback needs a check that no payment is `HELD`.
