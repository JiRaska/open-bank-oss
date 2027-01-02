# Operations

## Build & run

```bash
# Build (locally) — fast-jar (never uber-jar)
./gradlew :openbank-sepa-payment:quarkusBuild

# Run dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-sepa-payment:quarkusDev

# Local gate before a PR
./gradlew :openbank-sepa-payment:detekt ktlintCheck koverVerify build

# Generic image build (host-side gradle, then Docker COPY of quarkus-app/)
openbank-infra/scripts/build-push-service.sh sepa-payment
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/sepa-payments/...` | 8115 | business REST API |
| `/api/v1/info` | 8115 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8115 | Swagger UI (`quarkus.swagger-ui.path`) |
| `/q/openapi` | 8085 | OpenAPI spec (management) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/health` | 8085 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

> The management interface is enabled on a separate port `8085` with root-path `/q` (`quarkus.management.*`).

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **prod via Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | sanctions-service REST client (screening gate) |
| `AML_SERVICE_URL` | `http://localhost:8117` | aml-service REST client (case opening) |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | OPA advisory→enforce switch |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata for `/api/v1/info` |

The DB is reached via both reactive (`postgresql://…/openbank_sepa_payments`) and JDBC (Flyway) URLs. Redis at `redis://localhost:6379` backs idempotency.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — DB pool + Kafka producer + Redis.

Note for the **screening gate**: the sanctions/AML REST clients are wrapped in MicroProfile Fault Tolerance (circuit breaker, retry, timeout — see `openbank.resilience.*`). A sanctions outage does **not** fail readiness; it makes `createPayment` fail-closed (payment held in `RECEIVED`).

## FinOps tier (ADR-0057)

**T0 — Always-on.** As a money-path synchronous hop, sepa-payment must not eat a cold-start, so `minReplicas ≥ 1`; it never scales to zero. The tier is derived from measured behaviour and gated declared-vs-measured in CI.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="openbank-sepa-payment"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST (create incl. sync screen) | < 800 ms | includes DB write + 2× sanctions screen call |
| Outbox lag | < 10 s | age of oldest PENDING `sepa_payment_outbox` row |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Unsettled outbound booking attempts

`openbank_payment_unsettled_total{rail="SEPA",outcome="..."}` uses the Micrometer name `openbank.payment.unsettled`. Its five bounded outcomes are `mismatch`, `failed-replay`, `conflict`, `unexpected-status` and `transport-error`; all five series are registered at zero. Each unsuccessful provider attempt increments once, including separate retries; this is not a unique-payment count. Cancellation and matched successful responses increment nothing. `failed-replay` means a decoded FAILED response, not proof that this request was replayed. Labels contain no payment, account or user identities or provider exception text. Zero means no observed unsuccessful attempts since process start, not evidence that a booking completed. The shared values are defined once in `openbank-client-transaction` (`UnsettledOutcome`, #13669), so every rail calling transaction-service uses the same label strings.

Outbound settlement requires HTTP 201 and a COMPLETED transaction with an id whose type, source account, numeric amount, currency, rail and instruction type match the submitted request. The structured request maps `SCT` to `SEPA_CT` and `SCT_INST` to `SEPA_INST`, with `ONE_OFF` for both. These transaction fields do not themselves prove clearing completion or an instant-payment SLA. The existing `sepa-settlement-<payment-id>` key is unchanged. An existing booking under that key may still carry historical `SEPA_CT` or a null instruction type; a mismatched response remains unresolved. Do not infer that no old booking exists from today's strict request parsing, accept a mismatched booking, change its recorded history or submit a new key to force a retry. Establish the outcome through an approved reconciliation read path before corrective action.

The counter itself supplies no durable age. The outbound booking clock and separate refund clock described below add tracked timestamps, with explicit unknown historical coverage; the alerts and the re-drive are described at the end of this section. transaction-service still has no public read-only lookup by idempotency key; the runbook reads its database instead.

### Unresolved inbound returns (#13623)

A return is terminal `RETURNED` only after transaction-service proves a completed reversal with
its transaction ID. HTTP 503 means reconciliation is still required, not proof that no credit
occurred. The original payment row keeps the first return receipt, original transaction identity,
server-derived actor/correlation and reason; retries do not replace these values. The internal
`return_first_received_at` / `return_resolved_at` pair measures pending-refund age independently
of payment creation. These columns are not a new public payment status.

When transaction-service answers a reversal with HTTP 202, the SEPA adapter stops its retry
loop immediately. The approval is pending even if the body says `COMPLETED`. Keep the return
unresolved and check the approval queue before reconciling. Never submit the reversal again to
poll the queue or try to carry a staff approval in a service-account request.

Reconcile against transaction-service using `sepa-reversal-<original-payment-id>` and the original
transaction ID. Check the persisted reversal outcome before repeating the original return. Never
create a new payment or reversal key to clear an uncertain outcome. A missing original transaction
ID is `UNRESOLVED_ORIGINAL_TRANSACTION`; establish the original ledger identity through the existing
reconciliation process before any further financial action. Absence of an ID does not prove no debit.
Nothing retries on its own; `SepaPaymentRefundUnsettled` fires after an hour and the runbook re-drives it.
Legacy `RETURNED` rows are not retroactively certified refunded by this migration.

The current transaction REST API has no read-only lookup by idempotency key. This change does not
supply that missing operator integration or authorise a POST as a lookup. Use only an existing
approved reconciliation read path; without one, key-based operator recovery remains blocked.

API-contract note: `POST /api/v1/sepa-payments/returns` documents HTTP 409 when a state or persistence
conflict prevents the return/evidence commit, and HTTP 503 when reversal completion remains unproven.
Neither response proves that the ledger reversal did not occur. Preserve the original payment identity
and reversal key while reconciling. The ADR-0048 classifier with oasdiff 1.22.0 classifies these added
responses as additive: `1.16.0` → `1.17.0`; the served `/api/v1` major is unchanged. This contract axis
is independent of the automatically managed release version.

While a return intent is unresolved, conflicting terminal transitions are refused even when a
writer has read a fresh aggregate revision. General aggregate writes cannot clear the intent,
rewrite its request metadata or mark it resolved without the atomic return evidence. The database
also constrains pending intents to the existing `PROCESSING`/`COMPLETED` recovery states.

An initial settlement response may arrive after a return intent has committed without an original
transaction ID. Only the workflow's explicit settlement-completion operation may attach that first
ID after the existing adapter has validated the response against its exact original request.
That short transaction reloads the latest aggregate, preserves the return receipt and metadata,
and commits the attached identity and completion outbox row together. A compatible late callback
after completion/return emits no duplicate event; a conflicting identity or terminal state is refused.
This is not a historical identity lookup or general operator/PATCH permission to rewrite an intent.

The refund-only `openbank_payment_refund_unsettled_oldest_age_seconds` gauge has fixed labels
`rail="SEPA"` and `operation="refund"`. It reads the earliest unresolved durable return receipt,
not payment creation, outbound-booking start or clearing age. Before the first successful query it
is `NaN` (unknown); a successful empty query yields zero. Query failures preserve the last successful
timestamp/empty snapshot and do not record refresh liveness success. Cached timestamps continue to
age with the clock during a refresh outage. `SepaPaymentRefundUnsettled` alerts on it (1h).

### Payments stuck in RECEIVED

This is **by design** when screening returns REVIEW or is unavailable (fail-closed, ADR-0032).
1. Check whether the sanctions service is healthy: `curl $SANCTIONS_SERVICE_URL/q/health/ready`.
2. List held payments: `SELECT payment_id, status, created_at FROM sepa_payments WHERE status='RECEIVED' ORDER BY created_at`.
3. Check the matching AML cases in aml-service (alert codes `AML_HOLD` / `SCREENING_UNAVAILABLE`).
4. A held payment is released or rejected through the AML case lifecycle / a `PATCH …/status` transition, never automatically.

### Outbox lag growing

1. `SELECT count(*) FROM sepa_payment_outbox WHERE status='PENDING'`.
2. Check Kafka reachability and the dispatcher logs (`SepaPaymentOutboxDispatcher`).
3. Inspect `last_error` / `attempt_count` on FAILED rows; the circuit breaker may be open after repeated publish failures.

### Idempotency replay

A repeated `POST` with the same `Idempotency-Key` returns the cached response with `X-Idempotency-Replayed: true`. A blank key returns `400`. Do not "fix" by reusing a key with a different body — generate a new key per logical payment.

### DB / migrations

Never modify an applied migration (checksum mismatch → startup fail). For a settled live DB use `QUARKUS_FLYWAY_REPAIR_AT_START=true`, then remove it.

## Tech-stack version matrix

Resolved from `libs.versions.toml` at build, surfaced in `/api/v1/info`:

| Component | Version |
|---|---|
| Kotlin | 2.x |
| Quarkus | 3.x LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| PostgreSQL | 16 |
| Hibernate | Reactive (Panache) |

> Exact pinned versions are owned by `openbank-libs` `libs.versions.toml`; this service inherits them via the `openbank.quarkus-service` convention plugin.

## Deploy / release

Per-service CI pipeline + release-please (per-service component, `version.txt`). As a **money-path** service, a merge needs **2 approvals + an up-to-date threat model**. Image builds are fast-jar, host-side gradle then Docker COPY of `quarkus-app/`. CD via ArgoCD picks up the new image tag from the GitOps manifest.

## AML service mTLS in production

The production AML REST client uses the named `aml-authority` TLS configuration and the AML service's client-authenticated listener on port 8443. The deployment supplies a client certificate and the private CA trust bundle; TLS 1.3 is required. If AML calls fail after rollout, check the client certificate and CA mount, the production REST-client URL, and the network policy path to that listener together. Local development and tests continue to use their HTTP fixtures; a passing local HTTP test alone does not prove the deployed TLS handshake.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.


### Outbound booking clock (#13623)

`openbank_payment_booking_tracked_pending_oldest_age_seconds{rail="SEPA"}` measures the oldest tracked outbound booking obligation, recorded by the committed accepted VALIDATED → PROCESSING transition. For submissions covered by the dispatch marker, the clock starts at `scheme_dispatched_at`. This is separate from the refund clock. A matched, strictly validated settlement response resolves the marker together with original transaction identity, COMPLETED and its outbox event; pending refund metadata remains intact. Generic status writes cannot clear the obligation or certify settlement.

`openbank_payment_booking_unknown_coverage{rail="SEPA"}` separately counts rows with neither tracked start nor proof whose provenance is unknown, across all business statuses. Historical columns remain NULL without backfill; creation/submission time is not substituted. The tracked age is a lower bound when coverage is incomplete: unknown rows never suppress a known overdue age. Startup is NaN, successfully queried empty tracked set is zero, and query failure keeps the last timestamp aging. Zero age alone is not all-clear when unknown coverage is nonzero.

`SepaPaymentBookingUnsettled` alerts on it (30m); no new retry key or by-key lookup endpoint is introduced. Preserve `sepa-settlement-<paymentId>` and `sepa-reversal-<paymentId>`; reconcile ambiguity rather than creating another financial intent. Local supplied-ID fixtures do not prove a live provider response or deployed readiness.

### Unsettled booking alerts, re-drive and SCT vs SCT_INST (#13623)

`SepaPaymentBookingUnsettled` (open outbound booking clock older than 30m) and `SepaPaymentRefundUnsettled` (unproven return older than 1h) are in `openbank-infra/gitops/components/payments/prometheus-rules-unsettled.yaml` and are tested by `openbank-infra/tests/promtool/payment_unsettled_alerts_test.yaml`. The operator remedy (query transaction-service by key, then reconcile, reverse or re-drive) is `docs/runbooks/0032-payment-rail-unsettled-booking.md`.

Re-drive: `submitToScheme` re-enters for a `PROCESSING` payment whose booking clock is open (`booking_first_due_at` set, `booking_proven_at` null) and calls settlement again under the same `sepa-settlement-<paymentId>` key, without resubmitting to the scheme. A `PROCESSING` row with no tracked clock is never re-settled. Operators reach it with a Temporal reset of `sepa-payment-<paymentId>` to just before `SubmitToScheme`. A held return is re-driven by resubmitting the same pacs.004. Its stored intent and `sepa-reversal-<paymentId>` key are reused, and a 409, 202 or id-less reversal answer keeps it out of `RETURNED`.

SCT vs SCT_INST: the settlement request carries the distinction in `rail` (`SEPA_CT` / `SEPA_INST`), not only in `description`. No fee rule or scheme report reads it from the booking: billing has no rail-keyed fee, transaction-service decides same-day booking by the payee leg and not by the rail (`SettlementScope`), and clearing-service keeps its own rail enum. On the wire the pacs.008 that `SchemeGatewayAdapter` builds carries `PmtTpInf` as the EPC rulebooks require: `SvcLvl/Cd=SEPA` for both types, plus `LclInstrm/Cd=INST` for `SCT_INST`. The mapping is an exhaustive `when` over `SepaPaymentType`, so a new type must choose its own. The clearing simulator validates the block against the shared XSD and reads it (`ReceivedCreditTransfer.isInstant`), but does not decide on it. Instant payments run on `openbank-sepa-instant`, which sends the same `SEPA` + `INST` block.

Automatic re-settlement: because `submitToScheme` re-enters for a held payment, any Temporal retry of that activity (the workflow allows 3 attempts within 10 minutes, e.g. after a worker restart or a timeout following the PROCESSING write) now calls settlement again on its own. The key stays the same and the value date is pinned to the recorded booking due date (`booking_first_due_at`), so the request is identical to the first attempt. Each such attempt is counted in `openbank_payment_unsettled_total` if it does not settle.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Workflow activities and calls to other services

Payment activities run on Temporal threads and read and write the database on a Vert.x context. After a call to the scheme gateway or transaction-service, the activity returns to that context before it continues, so the write that records the answer is made in the same attempt, whichever thread the answer arrives on (#18759).

### One submission per payment (#19423)

The activity commits `scheme_dispatched_at` before it calls the scheme. An attempt that finds it does not submit again. The outgoing message ID is the full payment UUID in hexadecimal, independent of the customer end-to-end ID. A final answer must be a valid pacs.002 with exactly one transaction, the matching `OrgnlGrpInf/OrgnlMsgId`, the original pacs.008 message name, and the matching `OrgnlEndToEndId`. The scheme gateway must support these original references before SEPA submissions are enabled. On acceptance, the same recorded dispatch time pins the booking clock and value date for the first write and any recovery.

| What happened | Result |
|---|---|
| No connection, no service token, or an open circuit breaker | Nothing left. The marker is cleared, the payment stays `VALIDATED` and can be sent later. |
| Timeout, reset, HTTP error, unreadable or uncorrelated answer, or an answer without a final status (`RCVD`, `ACSP`) | The scheme may have it. The payment is held in `VALIDATED`. |
| The scheme answered and the status write failed | The answer is stored in `scheme_verdict`. The next attempt finishes the payment without calling the scheme. |
| The scheme answered and no write succeeded, or the worker stopped | The payment is held in `VALIDATED`. |
| A second attempt runs at the same time | It loses the claim and does not submit. |
| Cancel or reject while the payment may have been sent | 409. It fails only on the scheme's rejection. |

Within one call, the gateway client (`@Retry`, up to 3 attempts) repeats only an attempt that sent nothing. After its 5 second `@Timeout`, a reset or an HTTP error it does not send again. A payment validated by a release without the marker (`scheme_dispatch_tracked` is null) is treated as possibly sent.

| Metric (`rail="SEPA"`) | Meaning |
|---|---|
| `openbank_payment_scheme_dispatch_oldest_age_seconds{state}` | Age of the oldest `VALIDATED` payment in the state. |
| `openbank_payment_scheme_dispatch_payments{state}` | Number of such payments. `held` counts only claims older than 15 minutes. |
| `openbank_payment_scheme_submission_enabled` | 1 when the service submits to the scheme, 0 when it is switched off. |

The states are `held` (possibly sent, no finished answer), `unknown` (validated by a release without the marker) and `unsent` (never left). They are refreshed every 30 seconds. `unsent` is exported only while submission is switched on, so a deliberate stop raises no alert.

Alerts: `SepaPaymentDispatchHeld` (held over 15 minutes, critical), `SepaPaymentDispatchHeldMore` (another held payment, critical), `SepaPaymentDispatchUnknown` (warning) and `SepaPaymentNotSubmitted` (unsent over 1 hour, warning). Operator steps, and the three-step rollout and rollback with submission switched off, are in `docs/runbooks/0032-payment-rail-unsettled-booking.md`.

### Debtor standing before submission (ADR-0374, #15724)

Right before the claim, on every attempt, the activity reads the debtor account from account-service (`GET /api/v1/accounts/{id}`).

| Answer | Result |
|---|---|
| `ACTIVE` and `standing.mayDebit=true` | The payment is claimed and submitted. |
| A status other than `ACTIVE`, `mayDebit=false`, or 404 with the code `ACCOUNT_NOT_FOUND` | `REJECTED` with `DEBTOR_ACCOUNT_BLOCKED`. |
| No usable answer: an error, a timeout, another 404, a missing `standing`, or an active account with `restrictionReason=ACCOUNT_RESTRICTION_UNKNOWN` | The attempt fails and is repeated after about 1 and 7 minutes. No worker thread waits. If the last attempt has no answer either, `REJECTED` with `TECHNICAL_ERROR`. |

The last attempt is the third one, or an earlier one after which no other fits into the activity's 10 minutes. A rejected payment was neither sent nor booked. If no worker finishes an attempt within the 10 minutes, the workflow fails and the payment stays `VALIDATED` and unsent: `SepaPaymentNotSubmitted` reports it after 1 hour. The rail holds no funds reservation before the booking, so there is nothing to release.

A payment that may already have been sent is not checked: only the scheme's answer ends it, and an accepted payment is booked whatever the standing is by then.

After a rejection at submission, unless its reason is `SANCTIONS_HIT` or `AML_HOLD`, the owner of the debtor account is told (`TRANSACTION_FAILED` on `openbank.notification.requests`). A Temporal run of its own, `sepa-failed-notice-<payment id>` on the queue `openbank-sepa-payment-notices`, sends the notice. It retries for up to 7 days, because the owner is read from account-service too. The payment's workflow does not wait for it. The text names no control.

`openbank_payment_debtor_standing_checks_total{rail="SEPA",outcome}` counts the checks (`may_debit`, `may_not_debit`, `unavailable`) and `openbank_payment_debtor_standing_given_up_total{rail="SEPA"}` the payments rejected without an answer. `openbank_payment_rejected_notice_failures_total{rail="SEPA",step}` counts failed attempts to tell the customer (`not_scheduled`, `owner_unavailable`, `not_published`). Alerts: `SepaDebtorStandingUnavailable`, `SepaDebtorStandingGivenUp`, `SepaRejectionNoticeFailing` and `SepaRejectionNoticeNotScheduled`. The order of deployment is in `docs/runbooks/0032-payment-rail-unsettled-booking.md`.

An account that changes between the check and the claim, or whose change has not reached account-service yet, is not caught. See runbook 0032 before a rollback.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Independent review of a pending request

**Scope.** `sepaPayment.transitionStatus`.

Check the payment identifier and requested state transition. Reconcile the actual transfer status after the maker retries.

Use `/api/v1/sepa-payments/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `sepaPayment.approval.read` and
PATCH with `sepaPayment.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.sepaPaymentDisposition` prepares the vote. Its staff session
   needs an operator or admin seat, `agent:view`, `agent:execute`,
   `operator-approvals:decide` and the service role. During human review,
   the checker inspects the evidence, retypes the approval
   UUID and confirms once in the stepped-up console (ADR-0224 D7).
3. PATCH binds an explicit Boolean `approve` to the exact `requestFingerprint`,
   `action` and `createdAt` from GET. The service records one terminal vote
   and repeats the identity checks. After `APPROVED`, only the original maker
   may retry the identical command with `X-Approval-Id` and its usual signing,
   SCA, authorization and idempotency checks where applicable. `REJECTED` ends this proposal.

For 401/403 check authentication, authority and independence. For 404/409
refresh the service queue. After a timeout, reconcile the approval record and
request ID before acting again. Keep evidence and fingerprints out of logs.

**Runtime check.** With `AUTHZ_FOUR_EYES_NATIVE=true` (the runtime default), staff commands
in scope require a positive authorization decision, strong authentication and two distinct
people. A `202` response contains `status: PENDING_APPROVAL` and `approvalId`.
Keep the request unchanged. After an independent vote, submit the same command under the
original staff identity with `X-Approval-Id: <approvalId>`. Preserve the original idempotency
key where applicable. Confirm the final business status before any further attempt.
The service-wide `AUTHZ_FOUR_EYES_ENFORCE` setting governs the other actions.
Verify the store, queue, self-review denial, independent vote and single-use retry after rollout.
