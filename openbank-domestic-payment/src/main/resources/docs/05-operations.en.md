# Operations

## Build & run

```bash
# Build (fast-jar, never uber-jar)
./gradlew :openbank-domestic-payment:quarkusBuild

# Local gate before a PR
./gradlew :openbank-domestic-payment:detekt :openbank-domestic-payment:ktlintCheck \
          :openbank-domestic-payment:koverVerify :openbank-domestic-payment:build

# Image (golden runtime; Temurin 25 jlink + CDS on distroless/cc, ZGC)
# Per-service Dockerfile is a declaration stub; production uses Dockerfile.deploy.
openbank-infra/scripts/build-push-service.sh openbank-domestic-payment
```

> Always fast-jar (`-Dquarkus.package.jar.type=fast-jar`) and host-side build — `Dockerfile.deploy` copies `quarkus-app/` onto `openbank-golden-runtime:local`. The golden runtime image runs as uid 100 / gid 101 (`openbank`).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/domestic-payments/...` | 8116 | business REST API |
| `/api/v1/info` | 8116 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8116 | Swagger UI |
| `/q/openapi` | 8116 | OpenAPI spec |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) — management port |
| `/q/health` | 8085 | liveness + readiness (management port) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

The management interface is enabled on a **separate port 8085** (`quarkus.management.enabled=true`, root-path `/q`).

## Serverless tier (ADR-0057)

`domestic-payment` is a **money-path** service. Per ADR-0057, money-path hot paths are **Tier T0 (always-on)** — `minReplicas ≥ 1`, never scaled to zero: a synchronous payment hop must not eat a cold-start, and PSD2 expects payment availability. The tier is derived from measured behaviour and CI-checked against the declared tier; it is not hand-assigned here.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **must** be overridden in prod (Vault) |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | sanctions-service REST client (ADR-0032) |
| `AML_SERVICE_URL` | `http://localhost:8117` | aml-service REST client |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | OPA advisory vs enforce |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata in `/api/v1/info` |

Resilience knobs (`openbank.resilience.*`): circuit breaker (volume 15, ratio 0.5, success 5, delay 10s), retry (3, 500ms, jitter 200ms), timeout 15s. Outbox poll interval 5s. Rate limit 100 concurrent requests.

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — pod restart on failure.
- **Readiness:** `/q/health/ready` (port 8085) — DB + Kafka producer + Redis.
- Flyway `connect-retries: 10` (2s interval) tolerates a slow DB at startup.

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% (T0 always-on) | `up{service="openbank-domestic-payment"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST (create incl. sync screening) | < 500 ms | includes sanctions-service round-trip |
| Outbox lag | < 10 s | PENDING age (poll 5s, batch 25) |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Durable outbound booking clock

Acceptance into `SENT_TO_CLEARING` records the first booking-due timestamp in the same locked, revision-checked transaction as status and its outbox event, before the settlement activity. Retries preserve that timestamp and the existing `domestic-settlement-<paymentId>` key. Only a strictly matched completed transaction response with an identity permits the booking-proof timestamp and transaction identity to commit atomically with `SETTLED` and its outbox event. Generic status updates cannot clear a pending clock or certify coverage.

`openbank_payment_booking_tracked_pending_oldest_age_seconds{rail="DOMESTIC_CZK"}` reports the age of the oldest tracked pending marker across business statuses. It is a lower bound when coverage is incomplete, starts as NaN before a successful query, and is zero when the successfully queried tracked set is empty. A failed refresh retains the last durable timestamp and its age keeps increasing. `openbank_payment_booking_unknown_coverage{rail="DOMESTIC_CZK"}` separately counts rows without a start/proof whose coverage is unknown. Existing rows in every lifecycle state retain nullable unknown provenance without backfill; a generic write bypassing booking tracking also remains unknown across later terminal states. This count is conservative historical coverage, not proof that each counted row is unsettled. An empty tracked set does not establish all-clear while coverage is unknown.

These clocks are separate from payment creation, clearing dispatch, refunds and the existing stranded gauge. `DomesticPaymentBookingUnsettled` alerts on it (1h, below). No historical binding, new retry key, lookup/recovery API or retention policy is introduced.


### Unsettled internal booking outcomes

`openbank_payment_unsettled_total{rail="DOMESTIC_CZK",outcome="..."}` counts unsuccessful settlement attempts. Its Micrometer name is `openbank.payment.unsettled`. The bounded outcomes are `mismatch`, `failed-replay`, `conflict`, `unexpected-status` and `transport-error` for the transaction-service call, and `payee-lookup-unavailable` and `payee-unresolved` for an in-house payee that was not resolved; seven zero series are registered before any attempt. Retries count as separate attempts, not unique payments. Cancellation and matched successful responses do not increment it. `failed-replay` denotes a decoded FAILED response, not proof that this call was a replay. The metric rail label is `DOMESTIC_CZK`; the transaction request still uses `rail=DOMESTIC` and `instructionType=ONE_OFF`.

Settlement requires HTTP 201, a COMPLETED transaction with an id, and a match to the submitted type, account identities, amount, currency, rail and instruction type. A failed or uncertain attempt does not advance the payment from SENT_TO_CLEARING to SETTLED. The existing provider resilience and Temporal activity policies may retry; this counter does not change those policies or count the outer exception wrapper again. Preserve `domestic-settlement-<paymentId>` during investigation: a 409 or uncertain response is not proof that no booking occurred. Establish the transaction outcome through approved reconciliation tooling before corrective action; do not rotate the key or use a new booking POST as a lookup.

The attempt counter alone does not establish durable age or reconciliation. The separate tracked booking clock above adds partial durable coverage, not a public transaction lookup by idempotency key or a recovery endpoint; the age alert is below. The existing stranded-payment gauge remains unchanged and does not establish those missing guarantees. Neither a zero counter nor a successful local build proves reconciliation or deployment readiness.

### In-house transfer whose payee is not resolved

An in-house transfer (`OWN_ACCOUNTS`, `INTERNAL_CLIENT`) is booked with the payee's account or not at all. account-service is asked for that account twice.

**Before submission to the scheme.** If account-service answers that it does not hold the account (404 with the code `ACCOUNT_NOT_FOUND`), or the coordinates denote no issuable Czech account, the payment is `REJECTED` with `INVALID_ACCOUNT_NUMBER`. If the same lookup says the payee may not be credited (`mayCredit: false`), the payment is `REJECTED` with `BENEFICIARY_ACCOUNT_CLOSED`. Nothing is sent or booked, no booking clock opens, and the customer is notified. If account-service gives no answer, or the answer does not say whether the account may be credited, the payment is not rejected; it goes on and settlement asks again. A booking that transaction-service then refuses with `TARGET_ACCOUNT_NOT_CREDITABLE` is terminal: the payment is `REJECTED` rather than retried.

**At settlement**, before the booking is requested:

| Answer | Outcome counted | What happens |
|---|---|---|
| Account found | none | One booking: payer debited, payee credited. |
| Any other error, including a 404 without that code, a refused or dropped connection, an unreadable answer | `payee-lookup-unavailable` | This attempt requests no booking. Temporal asks again with growing pauses, at most 5 minutes apart, for up to 7 days. The payment completes on its own once account-service answers. |
| No answer within the 8-second limit of one attempt | none (the attempt is cancelled) | This attempt requests no booking. Two more attempts follow at once, then Temporal retries as above. |
| 404 `ACCOUNT_NOT_FOUND`, or coordinates that denote no issuable Czech account | `payee-unresolved` | This attempt requests no booking. The same retries run, but they succeed only if the account appears. |

The outcome describes one attempt. An earlier attempt, or a pod of an older version, may have booked under the same key, so only a lookup of `domestic-settlement-<paymentId>` in transaction-service shows whether the money moved. While nothing is booked, the payer is not debited and transaction-service holds no cover: the payment stays `SENT_TO_CLEARING` and the payer can still spend the money. `DomesticPaymentBookingUnsettled` fires after 1h in both cases, whatever the outcome label.

For `payee-unresolved`, follow "In-house payment whose payee is not resolved" in runbook 0032. It covers finding the payment, checking for a booking, confirming that the account is absent, and the rejection with finance's agreement: `PATCH /{id}/status` with `{"targetStatus":"REJECTED","rejectReason":"INVALID_ACCOUNT_NUMBER"}` (`rejectReason` is mandatory; roles `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`). An attempt in flight can still book after the status change, so check for a booking again once the workflow has ended. The booking clock stays open after the rejection. Do not book the debit by hand.

If the lookup shows a booking without a payee, do not reject. The runbook reverses it and ends the payment as `RETURNED`; the payee is paid only by a new payment. A payment that already reads `SETTLED` has no transition left and is escalated.

An external transfer never asks this question. Its debit has no internal payee.

### Payments stuck in RECEIVED

Expected when screening returns REVIEW (potential hit ≤ 0.85) or when sanctions-service was unavailable (fail-closed). Action:
1. List held payments: `GET /api/v1/domestic-payments?status=RECEIVED`.
2. Inspect the AML case in `aml-service` (case opened with alert `AML_HOLD` / `SCREENING_UNAVAILABLE`).
3. Resolve via `PATCH /{id}/status` → `VALIDATED` (cleared) or `REJECTED` with the appropriate reason. Do **not** auto-release.

### Sanctions-service outage

Symptom: every create returns `RECEIVED`, AML cases with `SCREENING_UNAVAILABLE`. This is fail-closed by design. Restore sanctions-service, then re-screen held payments via the manual review flow. Check the REST-client circuit-breaker state.

### Outbox lag growing

1. `SELECT count(*) FROM domestic_payment_outbox WHERE status='PENDING';`
2. Check Kafka reachability and the dispatcher logs (`DomesticPaymentOutboxDispatcher`).
3. Inspect `FAILED` rows: `SELECT event_id, last_error, attempt_count FROM domestic_payment_outbox WHERE status='FAILED';` — the publish path is wrapped in a circuit breaker, so a downstream Kafka outage trips it and recovers automatically.

### Delegated-spend activation and recovery

The delegated-spend receiver is intentionally default-off. Activate it only after the
`openbank.delegation.spend-reservation-state` consumer has rebuilt from `earliest`, its lag is zero,
and a terminal revision followed by a delayed reserved revision remains terminal in the projection.
The compacted stream is revision-folded: apply the greatest payload `reservationVersion`, never the
last record observed.

For the request-fingerprint cutover, quiesce payment creation, drain the configured request timeout
(`openbank.domestic.resilience.timeout.value-ms`, currently 15 seconds), then switch every writer to
the healthy new image, and only then reopen creation. Use a blue/green switch, not a mixed-version
rolling interval: a request already accepted by an old instance and retried against a new one during
a rolling deploy is exactly the ambiguous-fingerprint case this cutover exists to close, not one it
can resolve after the fact. An old nullable fingerprint is deliberately a `409
IDEMPOTENCY_KEY_REUSED`, not a replayable authority. Never tell the caller to retry with a new key
for an ambiguous request — that mints a second payment for one intent. Inspect payment status and
require operator reconciliation before deciding whether it already went through.

Enable the finalizer last. It may release only a binding that domestic-payment atomically finalized
as absent; timeouts and unknown outcomes remain reserved. Its workflow-liveness signal must be
present while enabled. To roll back, stop new delegated creates, drain/reconcile every reserved
binding and outbox record, then disable the writer — never reintroduce Redis or an unprovable legacy
fingerprint as request authority.

### Unreadable stored payment (500)

Every read of the payment (list, detail, confirmation) answers 500 with "A stored payment cannot be read" when a row holds a value the service does not know, for example a `reject_reason` written directly to the database. The list fails as a whole on purpose: it must not silently lack a payment. The log line "Stored domestic payment <paymentId> cannot be read" names the payment, the unknown value and, as `correlationId`, the `traceId` from the response. If a newer version of the service wrote the value (a rollout in progress or a rollback), the data is right: deploy the version that knows it. Otherwise correct the stored value through an approved data correction and keep the original value in the record of that correction. Do not put it in `reject_detail`, which customer-edge receives for most reasons. Never add an enum value just to make one row readable.

### Illegal status transition (409)

The caller attempted a transition the state machine forbids (see [03 — API](./03-api.md)). Not retryable; fix the caller's target status.

## Deploy / release

- Per-service path-scoped CI (only changed services build).
- Release via release-please from Conventional Commits; do not hand-edit `version.txt` (current `0.3.0`) or `CHANGELOG.md`.
- **Money-path:** 2 approvals + threat model required (`docs/threat-models/openbank-domestic-payment.md`); never auto-merged.
- CD: ArgoCD picks up the image tag bump in the GitOps manifests.

## AML service mTLS in production

The production AML REST client uses the named `aml-authority` TLS configuration and the AML service's client-authenticated listener on port 8443. The deployment supplies a client certificate and the private CA trust bundle; TLS 1.3 is required. If AML calls fail after rollout, check the client certificate and CA mount, the production REST-client URL, and the network policy path to that listener together. Local development and tests continue to use their HTTP fixtures; a passing local HTTP test alone does not prove the deployed TLS handshake.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

### Unsettled booking alert and re-drive (#13623)

`DomesticPaymentBookingUnsettled` fires when the oldest open booking clock is older than 1h (`openbank-infra/gitops/components/payments/prometheus-rules-unsettled.yaml`, tested by `openbank-infra/tests/promtool/payment_unsettled_alerts_test.yaml`). Temporal keeps retrying settlement every 5 minutes for 7 days under the same key, which heals a transient outage but never a deterministic answer. The operator remedy (query transaction-service by key, then reconcile, reverse or re-drive, including a reset of a workflow that has already failed) is `docs/runbooks/0032-payment-rail-unsettled-booking.md`.

## Payment type on pacs.008 (#13663)

The domestic adapter explicitly leaves the optional payment-type block absent. The EPC service
level SEPA is not a domestic clearing-scheme code; introducing the shared library field does not
make a domestic transfer a SEPA payment. The default no-block XML remains unchanged.
`DomesticPaymentPriority.INSTANT` still has no corresponding scheme code on this wire: choosing
the domestic scheme's service-level/local-instrument code remains unresolved. Do not interpret
this compatibility decision as proof that instant priority is communicated to the scheme.

## Fraud enforcement flag (#4403, ADR-0084 §4.2)

`openbank.domestic.fraud.enforcement-enabled` (env `OPENBANK_DOMESTIC_FRAUD_ENFORCEMENT_ENABLED`) is **off by default**. While off, every payment proceeds exactly as before and the would-be decision is only counted in `openbank_fraud_enforcement_decisions_total{decision,mode="shadow"}`. Calibrate on that metric before turning the flag on.

With the flag on, the `fraudGate` workflow activity fails closed: only a real ALLOW proceeds, DECLINE rejects the payment as `FRAUD_SUSPECTED`, and every other verdict (CHALLENGE, REVIEW, UNKNOWN, any synthetic verdict) holds the payment before scheme submission and opens a `FRAUD_REVIEW` case. A hold is released only by the `resolveFraudHold(RELEASE)` workflow signal; a REJECT signal, or no signal within 48 h, rejects the payment. An analyst decision on the `FRAUD_REVIEW` case sends it: `fraud-hold-resolution-in` (env `DOMESTIC_FRAUD_HOLD_RESOLUTION_CONSUMER_ENABLED`, off by default) reads `openbank.aml.events`, CLEARED releases and BLOCKED rejects. A decision counts only from the case the rail opened (idempotency key `aml-<paymentId>-FRAUD_REVIEW`) and only while the run is holding; any other signal is ignored and counted in `openbank_domestic_fraud_hold_signal_ignored{reason}`. Enable the consumer with the flag and never the flag alone, or every hold ends as `HOLD_TIMED_OUT`. **False hold**: an enforced hold an analyst CLEARED, `openbank_fraud_enforcement_hold_resolutions_total{decision="RELEASE",delivery="DELIVERED"}`. A timed-out hold was never judged and is not counted as false, only in the upper bound. A hold with `basis="SCORING_UNAVAILABLE"` is an availability fault, not a fraud signal. Every run of a payment, including one re-driven by the screening sweep, carries the same workflow id `domestic-payment-<paymentId>`, and the decision is signalled to that id with no run id, so it reaches whichever run currently holds; the sweep never starts a second run while one is open. `delivery="NOT_WAITING"` means no run was open (the hold had already ended by decision or timeout); it is logged at WARN and the payment's current status stands, so check it before re-deciding. The fraud reject path sends no customer notification (tipping-off). Rollback: set the flag to `false`; payments already waiting keep waiting for their signal or the timeout.

**Hold wait time**: `openbank_domestic_fraud_hold_duration_seconds{outcome=RELEASED|REJECTED|TIMED_OUT}` is the workflow time from the HOLD to the moment the run observed the analyst decision or the 48 h timeout. It is not analyst working time. Buckets run from 1 min to 48 h (`FraudHoldDurationMeterFilter`); p95 to release: `histogram_quantile(0.95, sum by (le) (increase(openbank_domestic_fraud_hold_duration_seconds_bucket{outcome="RELEASED"}[7d])))`.

## API identity on the mTLS listener

In production, `/api/*` accepts only bearer authentication, on both the plain HTTP listener and the client-authenticated mTLS listener, and requires an authenticated caller. A trusted client certificate is required for the TLS handshake on the mTLS listener but is transport authentication only: it cannot replace the caller's OIDC bearer token, so a certificate without a bearer receives HTTP 401. `GET /api/v1/info` and `GET /api/v1/config` remain public metadata. Route roles and OPA still decide what an authenticated caller may do. `DomesticPaymentListenerAuthParityIT` uses the production listener shape and verifies over real HTTP that a certificate-only request receives 401.

## Debtor account check before submission (ADR-0374)

Right before a payment is claimed for the scheme, `submitScheme` reads `standing.mayDebit` of its debtor account from account-service. This happens with the admission chain on or off, for every transfer scope and every caller, and also after a hold was released. The answer is never kept.

- **`true`**: the payment goes on. Only an `ACTIVE` account without a restriction answers `true`, so `DORMANT`, `FROZEN`, `CLOSED` and `PENDING_ACTIVATION` accounts do not.
- **`false`, an account status other than `ACTIVE`, or an account that account-service does not know** (404 with `ACCOUNT_NOT_FOUND`): the payment is `REJECTED` with `DEBTOR_ACCOUNT_BLOCKED`. Nothing was sent or booked, and the status event releases a delegated spend. The customer reads a neutral text without a reason.
- **No usable answer** (timeout, error, no `standing`, another account id, or `restrictionReason=ACCOUNT_RESTRICTION_UNKNOWN`): the payment is not sent and stays `VALIDATED`. The activity asks again after about 1 and 7 minutes, sooner if little is left of its ten minutes. If the last attempt has no answer either, the payment is `REJECTED` with `TECHNICAL_ERROR` and the payer can submit it again.

A payment that already carries `scheme_dispatched_at` may have been sent, so it is not checked and never refused here.

Metrics: `openbank_payment_debtor_standing_checks_total{rail="DOMESTIC",outcome="may_debit|may_not_debit|unavailable"}` (one per attempt) and `openbank_payment_debtor_standing_given_up_total{rail="DOMESTIC"}`. Alerts: `DomesticDebtorStandingUnavailable`, `DomesticDebtorStandingGivenUp`, `DomesticDebtorStandingRefusalsHigh`. For the first two, check that account-service is up and that its restriction coverage is current. For the third, check whether the refused payments share one debtor account, for example one that a service pays out from.

If the account owner cannot be resolved when a payment is rejected, the notice is sent by a run of its own, `domestic-failed-notice-<payment id>`, on the task queue `<rail queue>-notices`. It retries for 7 days; giving up is counted in `openbank_payment_failed_notice_given_up_total`.

If the run of a payment fails before submission, for example because no worker ran for ten minutes, a sweep every 5 minutes rejects the payment. A fraud or screening rejection that was already decided keeps its reason; everything else ends as `TECHNICAL_ERROR`. The owner is told only if no control objected. The sweep acts only for a `VALIDATED` payment without `scheme_dispatched_at` whose run Temporal reports as failed, and counts it in `openbank_payment_submission_abandoned_total` by `step`. A payment rejected with `SANCTIONS_HIT`, `AML_HOLD` or `FRAUD_SUSPECTED` is never announced to the owner. The scheme code `RR04` maps to `AML_HOLD`.

Rollout needs no order: the payment workflow and its history are unchanged. Rollback is the previous image; open notice runs then wait until a newer worker is back.

## Payment admission chain (ADR-0374)

`openbank.domestic.admission.enabled` (env `OPENBANK_DOMESTIC_ADMISSION_ENABLED`) is **off by default**. While off, every payment follows the path described above and no payment is ever `HELD`.

With the flag on, a new payment is admitted by one activity before anything else runs. The controls run in a fixed order and the first refusal ends the admission, so a payment that must be refused costs no later call:

1. **Standing**: account-service's `standing.mayDebit` for the debtor account. `false` rejects the payment as `DEBTOR_ACCOUNT_BLOCKED`.
2. **Sanctions**: the ADR-0032 screen. A hit rejects as `SANCTIONS_HIT`; a potential match holds.
3. **Fraud**: the ADR-0084 score, enforced only while `openbank.domestic.fraud.enforcement-enabled` is on. DECLINE rejects as `FRAUD_SUSPECTED`; REVIEW and CHALLENGE hold.

Authority, limits, AML destination risk and payee verification are not run on this rail yet and each admission records that, with the reason.

A control that **cannot answer** (timeout, dependency down, an account lookup without `standing`) never admits the payment. The payment is `HELD` at once and evaluated again every 15 minutes, up to five times. If the control answers and admits, the payment proceeds with no human involved. If it still cannot answer after the fifth attempt, the hold becomes a case.

One admission has a budget of 30 seconds in total (`openbank.domestic.admission.budget`). When it runs out while a control is still being asked, that same activity attempt records the hold: the activities of this service resume on their Vert.x context after every call to another service, so a late or timed-out answer does not prevent the write that follows it. A payment that stays `RECEIVED` after a control timed out is therefore a fault, not an expected wait.

A **hold that needs a human** writes a `PAYMENT_HELD` event in the same transaction as the move to `HELD`. aml-service opens exactly one case from it (alert code `PAYMENT_HELD`, idempotency key `payment-hold:domestic:<paymentId>`). The rail calls no case endpoint. Deciding that case ends the hold: `CLEARED` releases, `BLOCKED` rejects as `AML_HOLD`; any other status keeps the payment waiting. A release evaluates the whole chain again first. The payment is sent only if every control answers and none refuses: a payment whose account was frozen during the hold, or whose screening now finds a hit, is rejected instead of sent, and while a control still cannot answer the payment stays `HELD`. A case decision covers exactly the evidence the case was shown (`hold_case_reasons` on the payment row: step, reason and a fingerprint of that control's evidence). The same reason on other evidence, such as another matched list entry, is not covered, and a match that does not name its list entry never is. A sanctions case shows every list entry that matched, with its list, entry id, name and score, and its decision covers exactly those entries. Each evaluation of a payment asks sanctions-service for a new screening; a retried attempt of the same evaluation reuses its request key, and a screening that is 24 hours old is made again. While a released hold waits for a control, every evaluation, one each 15 minutes, screens both names again. A case decision does not stand in for a control that never answered, so an outage that turned payments into cases cannot send them unscreened; and when a control reports at release something the case was not asked about, the payment stays `HELD` and a further review is requested as a case of its own (`hold_review`, case key `payment-hold:domestic:<paymentId>:<n>`), inside the same 48 hours. A hold is rejected 48 hours after the payment was first held unless it was released before that; a decision that arrives later is refused, and one accepted but not applied by then is not applied. The run notices within 15 minutes. The decision arrives on `fraud-hold-resolution-in` (env `DOMESTIC_FRAUD_HOLD_RESOLUTION_CONSUMER_ENABLED`), which must be on whenever the chain is on, or every hold ends by expiry. aml-service's `payment-held-in` (env `AML_PAYMENT_HELD_CONSUMER_ENABLED`) must be on too, or no case is opened.

Before moving a cleared payment to `VALIDATED`, the rail reads the debtor account's available balance in the payment currency from account-service. Insufficient funds rejects the payment as `INSUFFICIENT_FUNDS` before scheme submission. If no usable balance is returned, the payment stays `HELD` and retries within its original expiry. The check reads the balance at the time of release.

The customer is not shown a hold, nor which control rejected a payment: the customer edge reads a `HELD` payment as `RECEIVED`, on the payment resource and on the submission lookup, and reads a rejection for `AML_HOLD`, `SANCTIONS_HIT`, `FRAUD_SUSPECTED` or `DEBTOR_ACCOUNT_BLOCKED` as `DECLINED`. It never reads `rejectDetail`, which can carry a code of the scheme. Operators and the admin UI read the real status, reason and detail.

**A hold lives on the payment row, not in its workflow run.** The row records when the payment was held (`held_at`), when its case was requested (`hold_case_requested_at`) and what the case decided (`hold_decision`). The decision is written to the row by the consumer before the run is told anything, and the run only ever reads the row: when nudged, and every 15 minutes regardless. So it does not matter in which order the decision, the run and a restart happen. On every tick the screening re-drive sweep offers a run to the least recently checked `HELD` payments (`run_checked_at`); Temporal refuses the offer while a run is open, and a payment whose run is gone gets a new one. `openbank_payment_admission_hold_runs_recovered_total` counts those; any increment is a run that died. `redrive_attempts` counts re-drives that started a run, nothing else.

**Fraud is scored once per payment.** The first real score is stored on the payment and reused by every later evaluation, because fraud-service stores and counts every score it gives.

`PATCH /api/v1/domestic-payments/{id}/status` answers 409 for a `HELD` payment always. With the chain on, or for a payment created while it was on, it also answers 409 for a `RECEIVED` payment while a re-drive attempt is left or a workflow run is open. A `RECEIVED` payment with its re-drive attempts spent and no open run is picked up by nothing; an operator can end it with `REJECTED` or `CANCELLED` (never `VALIDATED`). `openbank_domestic_payments_redrive_exhausted` counts such payments and `DomesticPaymentRedriveExhausted` alerts on them. The endpoint starts no workflow and cannot be used to release a hold. It also answers 409 for `REJECTED` or `CANCELLED` while `scheme_dispatched_at` is set and the payment is not yet `SENT_TO_CLEARING`: that payment may already have been sent, so the operator change does not land. After the scheme accepts, the `SENT_TO_CLEARING` rejection in the payee-unresolved procedure above still lands.

Metrics: `openbank_payment_admission_decisions_total{rail,decision}`, `openbank_payment_admission_step_unavailable_total{rail,step,cause}` (an outage, as opposed to a suspicious payment), `openbank_payment_admission_hold_ends_total{rail,end}`, `openbank_payment_admission_hold_resolutions_total{rail,decision,delivery}`, `openbank_domestic_payments_held_oldest_age_seconds` (age of the longest-running hold, counted from the hold; `DomesticPaymentHeldPastExpiry` alerts above 50 hours), and `status="HELD"` on the non-terminal payment gauges. `delivery="NOT_WAITING"` means a case decision that was not accepted: the hold already had a decision, had run its term, or had ended; the payment's current status stands.

Task queues: pre-chain runs are started on `openbank.temporal.task-queue`, runs that go through admission on that name with `-admission` appended. Every pod of this build polls both, whatever the flag says. A pod of an image from before the chain polls only the first, so it is never handed a task of an admission run.

Rollout: while the flag is off, no order is required. **Turn the flag on only when no pod of an earlier image runs, and before an earlier image runs again turn it off and wait until no payment with `admission_required` is `RECEIVED` or `HELD`.** An image from before V29 that polls the admission queue does not write `admitted_at`, so a payment it admits is not sent and is later rejected as a technical error. A run started with the flag off is, event for event, a run of the previous image, so pods of both images can serve it. A run started with the flag on is served only by pods that poll the admission queue; while none is up it waits. The flag can differ between pods of this image: each new payment follows the pod that accepted it.

Rollback of the flag: set it to `false`. New payments take the path without the chain. A payment created for admission (`admission_required`) stays with the chain on every pod, whatever its flag says: the re-drive gives it an admission run, the steps outside the chain refuse to validate, reject or send it, and it is sent only once the chain has recorded `admitted_at`. One exception: the abandoned-submission sweep rejects a `VALIDATED` payment that was never sent and whose run failed, also without `admitted_at`. Payments already `HELD` keep their hold path until released, rejected or expired.

**Fraud enforcement switched off during a hold** (`openbank.domestic.fraud.enforcement-enabled=false`) releases a payment that was HELD for fraud once its case is CLEARED, without anyone deciding on the fraud evidence: the fraud control no longer applies. That is an operator-controlled release by configuration. It is counted as `openbank_payment_admission_hold_ends_total{end="RELEASED_CONTROL_NOT_APPLICABLE"}` and logged at WARN with the lapsed control. A control that asks for a review without naming what it found (a sanctions review with no matched entry, or with entries that do not all fit into the evidence: ten values of 256 characters for the two names together, each entry whole in one value, five values for each name when both need them) is treated as unavailable, not reviewable: the payment stays HELD without a case and the control is asked again.

Rollback of the image to one from before the chain is **allowed only once admission is switched off and no payment is HELD**. That image has no `HELD` status: it cannot read a `HELD` row, and it does not poll the admission queue, so an open admission run would be stranded. Runbook, in order: (1) set `OPENBANK_DOMESTIC_ADMISSION_ENABLED=false` and deploy it; (2) wait until `sum(openbank_domestic_payments_non_terminal{service="domestic",status="HELD"}) == 0` (every hold released, rejected or expired; the gauge refreshes every 30 s), and until no admission run is open on the admission task queue; (3) only then roll the image back. Do not roll back with `HELD` rows present: old code is not made to tolerate them.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

The funds check for a held payment reads the Account balance pocket for the currency of that payment. A missing pocket or a reply for a different account or currency does not release the payment. Deploy the currency-aware Account balance read before this client change.

## PostgreSQL operator approval pilot

The deployment default uses Redis for operator approvals. A pilot image can select PostgreSQL at build time with `openbank.approval.store=postgres`. The additive V26 migration also runs with the Redis backend.

Before a backend switch, quiesce governed requests and wait for in-flight claims and payment handlers to finish. Reconcile any unresolved business outcomes and keep writers quiesced until the switch completes. A consumed approval records an authorization claim. Check the associated payment and outbox separately for the business outcome.

Use authorized read-only aggregate evidence from the authoritative source backend showing zero unexpired pending and zero unexpired approved-but-unclaimed approvals for Domestic Payment. Verify the source database, namespace and complete writer coverage independently. The Redis pending inbox shows only pending approvals. A checker decision removes the record from that inbox and sets a fresh 24-hour Redis TTL. Unattributed legacy records, unknown lifetimes, or an incomplete observation prevent a drain verdict.

If a complete aggregate observation is unavailable, the expiration window must cover the longest verified lifetime of every relevant Redis record format, measured from the last creation or checker decision that could leave a live approval. The current Redis pending default and decision TTL are both 24 hours. An older-format record can keep its remaining TTL when migrated to the current Redis layout. Confirm that coverage before relying on time alone to establish expiration. Reconcile claims and payment outcomes independently of this wait.

A rollout must use a single approval backend across all replicas. Apply the same drain and reconciliation before rolling back, retain the PostgreSQL table, and preserve consumed decisions to prevent replay.

Keep writers quiesced until the snapshots report `SNAPSHOT_CONSISTENT` with the expected number of ready replicas. From the repository root, run the offline drift check below. Use a freshly exported Payments Argo Application and observed Domestic Payment Rollout from the same authorized sandbox, and the desired Domestic Payment Rollout rendered from the independently established full GitOps source commit. Render the declared Payments Application as `source-app.json` from the same authoritative checkout. Keep these snapshots outside the repository.

```sh
python3 .github/scripts/check-deploy-drift.py --source-revision "$GITOPS_COMMIT" \
  --domestic-approval-rollout source-app.json observed-app.json desired-rollout.json observed-rollout.json
```

A `NO_GO` or incomplete observation keeps the cutover on hold. `SNAPSHOT_CONSISTENT` means that the source repository and revision, rollout generation, ready replicas and immutable image reference agree across the supplied snapshots. It does not say which approval store the image was built for: an image built for Redis gives the same result. It refuses explicit approval-store environment entries, environment imports and container command or argument overrides. Inspect other runtime configuration sources, including mounted configuration and the image defaults, as part of separate backend verification. Independently verify the running image and signed PostgreSQL build evidence, and retain the drain and outcome reconciliation before resuming writers.

The PostgreSQL record retains the original authorization deadline and request binding. Cleanup runs on every replica. Each one deletes up to 500 records per minute once they are more than one day past expiry. Before wider rollout, verify restart and failover with a pending approval and one ledger posting when the maker retries the same payment.

### Find consumed approvals without a status change

The claim and the payment change commit in two transactions, claim first. A crash in between, or a transition the service refuses, spends the approval without moving the payment. A retry with the spent approval ID is paused again and returns a new approval ID; it does not execute.

The `ApprovalClaimReconciliation` scheduler runs this read-only query on a schedule — `openbank.domestic.approval-reconciliation.cron`, default every 5 minutes (`0 */5 * * * ?`), with kill switch `openbank.domestic.approval-reconciliation.enabled` (default `true`). The bean exists **only in the `postgres` approval-store build variant**; the default Redis image does not carry it and registers nothing. Each run sets the gauge `openbank_domestic_approval_unreconciled_claims` to the finding count (0 when clean, initialised to 0 at registration) and records a `domestic-approval-reconciliation` workflow-liveness heartbeat with a 5-minute expected interval.

Alerts (`openbank-infra/gitops/components/payments/prometheus-rules-approvals.yaml`, behaviour-tested by `openbank-infra/tests/promtool/approval_reconciliation_alerts_test.yaml`): `DomesticApprovalClaimsUnreconciled` (warning) fires while the gauge stays above 0 for two schedule intervals (`for: 10m`); the fleet `WorkflowLivenessStale` fires when the run itself stops succeeding (age past 2x its expected interval, `for: 15m`); `DomesticApprovalReconciliationGaugeAbsent` (warning) fires when the heartbeat exists but the gauge series does not, i.e. the finding alert has gone blind. The operator follow-up for a finding is runbook `docs/runbooks/0032-payment-rail-unsettled-booking.md` ("Domestic approval claims unreconciled").

**Retention invariant — evidence dies with outbox retention.** The query proves "no status change names this claim" only while the SENT `domestic.payment.status-changed` outbox rows are still there, so `openbank.outbox.retention.sent-days` (default 7) must exceed the schedule interval (5 min) + the query's 5-minute recency window + the approval lifetime (~2 days: approvals are deleted one day after expiry, which is ~24 h after creation). A shorter setting must not go below that sum or claims that DID take effect start being listed too. Once both windows have passed, an unreconciled claim is invisible to the query and purged from the approvals table — coverage ends with retention, so act on a finding within it.

For a manual pass (scheduler disabled, or a pre-alert pod) run the query against the payments database:

```sh
psql -X -v ON_ERROR_STOP=1 -f openbank-domestic-payment/src/main/resources/db/reconciliation/approval-claims-without-status-change.sql
```

The result is valid only for approvals claimed after every replica runs this build. During a rollout, a replica of the previous build changes the status without recording the approval ID, so the query can list its claims as lost although they took effect. Compare `claimed_at` with the time the rollout completed, and check the payment before asking for a new approval.

Each row is a claim older than five minutes that no status change names. The service records the approval ID with the change it authorized, so a replacement request or a change by the payment workflow does not hide a lost claim. Compare `payment_status` and `next_status_change_at` with `summary`, the request the checker approved. If the change is still needed, the maker sends the request again and a second operator decides the new approval. Never edit the spent record. An empty result covers only claims older than five minutes that have not yet been purged.

### Verify the packaged approval backend

Build the candidate from a clean checkout using the same packaging and library SBOM task as the signed image workflow. Use a fresh service build directory for each backend. The example selects PostgreSQL during Quarkus augmentation.

```sh
OPENBANK_APPROVAL_STORE=postgres ./gradlew :openbank-domestic-payment:clean \
  :openbank-domestic-payment:verifyPackagedLibrarySbom -Dquarkus.package.jar.type=fast-jar --no-build-cache
python3 openbank-domestic-payment/src/test/scripts/approval_build_variant.py --expected postgres
```

With the repository defaults and no build-time override, build again from a fresh service build directory and verify with `--expected redis`. The check reads the generated Arc approval beans, revalidates the library SBOM receipt and emits package file hashes. Record this observation with the exact source and signed image digest when using it as release evidence. Verify running behavior separately using the restart proof.

### Reproduce the local restart proof

`approval_restart_e2e.py` is a manual harness. No CI job runs it, so a green build says nothing about restart or failover. Run it and record the result for the exact revision before relying on it. CI covers the store itself on real PostgreSQL: transitions, expiry, the pending limit, request binding, the purge and the reconciliation query.

Run from the repository root with a local Unix Docker endpoint, Java, OPA and Python with PyYAML and cryptography. Pull the digest-pinned images once, then build the PostgreSQL pilot artifact and run the test:

```sh
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --images | xargs -n1 docker pull
OPENBANK_APPROVAL_STORE=postgres QUARKUS_PROFILE=restart-proof ./gradlew :openbank-domestic-payment:quarkusBuild
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py
```

The test uses disposable loopback PostgreSQL, Valkey, Redpanda and Temporal. It runs two fast-jar processes with the deployed OPA policy and synthetic signed bearer tokens. After the first process stops, a submitted payment must replay with the same ID while a pending approval remains available to a distinct checker. The proof covers one payment aggregate, one submission event, one status-change event and one Temporal workflow.

### Reproduce the local restart and Ledger posting proof

Build the three downstream fast-jars and run the same harness in Ledger mode. The PostgreSQL Domestic Payment fast-jar and infrastructure image digests from the approval proof are also required.

```sh
QUARKUS_PROFILE=restart-proof ./gradlew :openbank-transaction-service:quarkusBuild :openbank-ledger-service:quarkusBuild :openbank-balance-service:quarkusBuild
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --ledger
```

This mode submits a synthetic payment before Domestic Payment starts its worker. After the process stops, a second process starts the worker and receives the same request and idempotency key. The test checks the replayed payment ID, a single settled payment, a single completed Transaction linked to that payment, one Temporal execution per service and a single posted Ledger journal. After funding the payer with 100 CZK through Ledger, it checks that the 40 CZK debit projects to a 60 CZK booked balance through Redpanda. The locally issued bearer tokens exercise the deployed OPA policies. The clearing acknowledgement, screening results and account metadata come from loopback fixtures.

### Reproduce local PostgreSQL promotion

Run the approval and Ledger scenarios separately using the artifacts above:

```sh
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --failover
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --failover --ledger
```

These modes create a disposable physical replica from the pinned PostgreSQL image. They wait for the replica to replay the primary's flushed WAL and verify that it has the pending approval and payment. They keep the first Domestic Payment JVM running, kill the primary, explicitly promote the standby and reroute the loopback database endpoint. The checker reads the pending approval from the original JVM after the switch. The approval run consumes it once with separate maker and checker identities. The Ledger run then starts a second JVM to enable the payment worker and verifies that replay yields exactly one settled payment and one matching journal.

The report measures primary kill through database writability and the time from writability until the original JVM reads the approval. Automatic promotion is covered by the local CloudNativePG drill below. The deployed outage timing and asynchronous data-loss window require measurements in the target environment.

### Reproduce automatic CloudNativePG failover locally

This drill stops an entire worker in a dedicated local KIND cluster. Use KIND 0.30.0 and the pinned Kubernetes image below with the same fast-jars and Docker fixtures as the restart proof. The generated fixture uses the deployed two-instance asynchronous setup, PostgreSQL image and host anti-affinity. It substitutes local storage and omits the cloud backup and PodMonitor settings.

```sh
(
set -eu
proof_docker_host=${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}
case "$proof_docker_host" in unix:///*) ;; *) exit 1 ;; esac
export DOCKER_HOST=$proof_docker_host
unset DOCKER_CONTEXT
proof_dir=$(mktemp -d)
cnpg_cluster=openbank-cnpg-proof$(date +%s)
proof_script=openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py
cat > "$proof_dir/kind.yaml" <<'YAML'
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
networking:
  apiServerAddress: "127.0.0.1"
nodes:
- role: control-plane
  extraPortMappings:
  - containerPort: 30432
    hostPort: 0
    listenAddress: "127.0.0.1"
- role: worker
- role: worker
YAML
kind create cluster --name "$cnpg_cluster" --kubeconfig "$proof_dir/kubeconfig" \
  --config "$proof_dir/kind.yaml" \
  --image kindest/node:v1.34.0@sha256:7416a61b42b1662ca6ca89f02028ac133a309a2a30ba309614e8ec94d976dc5a
trap 'kind delete cluster --name "$cnpg_cluster" --kubeconfig "$proof_dir/kubeconfig"' EXIT
cat > "$proof_dir/operator.yaml" <<'YAML'
nodeSelector:
  node-role.kubernetes.io/control-plane: ""
tolerations:
- key: node-role.kubernetes.io/control-plane
  operator: Exists
YAML
helm install cnpg cloudnative-pg --repo https://cloudnative-pg.github.io/charts \
  --version 0.29.1 --namespace cnpg-system --create-namespace --wait -f "$proof_dir/operator.yaml" \
  --kubeconfig "$proof_dir/kubeconfig" --kube-context "kind-$cnpg_cluster"
python3 "$proof_script" --cnpg-fixture | \
  kubectl --kubeconfig "$proof_dir/kubeconfig" --context "kind-$cnpg_cluster" apply -f -
kubectl --kubeconfig "$proof_dir/kubeconfig" --context "kind-$cnpg_cluster" -n payments \
  wait cluster/domestic-payment-db --for=condition=Ready --timeout=180s
python3 "$proof_script" --cnpg-kubeconfig "$proof_dir/kubeconfig" --ledger
)
```

Use a fresh cluster per run. Omit `--ledger` to execute the preserved approval with a separate checker. The harness verifies the local Docker node, the dedicated kubeconfig, the opt-in namespace and both CNPG-owned writer Services before fault injection. It waits for the standby to replay the committed payment and pending approval, stops only the primary's worker and lets CNPG elect the standby. The application keeps its loopback endpoint. The report measures the time to a writable standby and the original JVM's reconnect separately. These timings describe one local drill with pre-replayed WAL. Deployed outage timing and the asynchronous data-loss window depend on the target environment.

## Payment limits before submission (ADR-0374)

Off by default: `OPENBANK_DOMESTIC_PAYMENT_LIMITS_ENABLED`. Turn it on only after account-service serves the reservations and has its default limits, because without them every payment is refused. It does not need the admission chain.

After the debtor account check, `submitScheme` reserves the payment's amount in account-service under the payment id. Transfers between one customer's own accounts are not limited.

- **Reserved**: the payment goes on. The reservation is confirmed once the scheme's acceptance is stored.
- **Over the per-payment or daily limit, or not in the account's own currency**: the payment is `REJECTED` with `AMOUNT_LIMIT_EXCEEDED`, unsent.
- **No usable answer** (timeout, error, no limits configured): the payment is not sent. It asks again like the debtor account check, and the last attempt rejects it with `TECHNICAL_ERROR`.

The amount is released only when the payment was never sent or the scheme refused it. While the outcome is unclear, or the payment can still be sent, it stays reserved.

A confirmation or release that fails changes nothing about the payment. The reservation stays open and the amount stays used for that day. It is counted in `openbank_payment_limit_settlement_failures_total{rail="DOMESTIC"}`. Answers are counted in `openbank_payment_limit_answers_total{rail="DOMESTIC",outcome="reserved|over_limit|other_currency|unavailable"}`.

To roll back, turn the switch off. Reservations that are still open then stay open; they only affect the day they were made.

## Independent review of a pending request

**Scope.** `domestic-payment.transitionStatus`.

Check the domestic instruction and the requested next state. Verify the actual outcome against the native payment record.

Use `/api/v1/domestic-payments/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `domestic-payment.approval.read` and
PATCH with `domestic-payment.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.domesticPaymentDisposition` prepares the vote. Its staff session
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
