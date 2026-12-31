# Operations

## Build & run

```bash
# Build (fast-jar — never uber-jar)
./gradlew :openbank-swift-service:quarkusBuild

# Dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-swift-service:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build
```

Docker image: assembled by `.github/workflows/Dockerfile.deploy` from a host-side fast-jar onto `openbank-golden-runtime` (Temurin 25 jlink + CDS on distroless/cc, non-root `openbank` user uid 100 / gid 101, `quarkus-app/` fast-jar layout, `-XX:+UseZGC`, `EXPOSE 8122`; ADR-0410). Generic build helper: `openbank-infra/scripts/build-push-service.sh swift-service` (host-side `quarkusBuild`, not in-Docker Gradle).

## Endpoints / ports

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/swift/...` | 8122 | business REST API |
| `/api/docs` | 8122 | Swagger UI (`always-include: true`) |
| `/api/v1/info` | 8122 | ServiceInfoResource (build metadata) |
| `/q/openapi` | 8085 | OpenAPI document |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/health` | 8085 | SmallRye Health (liveness + readiness) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management interface is enabled on a separate port (`quarkus.management.port: 8085`, root-path `/q`).

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod (Vault)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **MUST be overridden in prod** |
| Kafka bootstrap | `localhost:29092` | `quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers` |
| Redis hosts | `redis://localhost:6379` | cache/idempotency support |
| `OPA_URL` | `http://localhost:8181` | OPA sidecar base URL (ADR-0034) |
| `OPA_PATH` | `/v1/data/openbank/rest/allow` | OPA query path |
| `OPA_TIMEOUT_MS` | `500` | OPA decision timeout |
| `AUTHZ_ENFORCE` | `false` | OPA **advisory by default**; flip to enforce |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata surfaced in `/api/v1/info` |

Security headers are set at the HTTP layer (CSP `default-src 'self'`, HSTS, `X-Frame-Options: DENY`, nosniff, etc.). CORS allows `http://localhost:3000` with `Idempotency-Key` among the allowed headers.

## Resilience (config-driven)

- **Rate limit:** enabled, `max-concurrent-requests: 200`.
- **Circuit breaker:** request-volume-threshold 10, failure-ratio 0.4, success-threshold 3, delay 15s.
- **Retry:** max 2, delay 1s, jitter 0.5s. **Timeout:** 60s.
- **Outbox dispatch** has its own SmallRye Fault Tolerance annotations (see [02 — Architecture](./02-architecture.md)).

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC running.
- **Readiness:** `/q/health/ready` (port 8085) — datasource (and configured messaging/redis) reachable.

Graceful shutdown: `quarkus.shutdown.timeout: 30s`.

## Serverless tier (ADR-0057)

`openbank-swift-service` is a **money-path** HTTP service ([ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md)). High-value wire instructions are availability-sensitive, so the appropriate tier is **T0 — Always-on** (`minReplicas ≥ 1`, never scales to zero); a move to a lower tier would require the ADR-0030 threat model + 2 approvals and must be justified by measured idle behaviour. The tier is derived from measured traffic, not hand-assigned.

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | `up{service="swift-service"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST (submit) | < 300 ms | includes validate + DB write |
| Outbox lag | < 5 s (dispatcher polls every 5s) | pending-age on `swift_outbox` |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Unsettled internal booking outcomes

`openbank_payment_unsettled_total{rail="SWIFT",outcome="..."}` counts unsuccessful transaction-service attempts. The bounded outcomes are `mismatch`, `failed-replay`, `conflict`, `unexpected-status` and `transport-error`; five zero series are registered before any attempt. Retries count as separate attempts, so this is not a count of unique messages. Cancellation and matched successful responses do not increment it. `failed-replay` denotes a decoded FAILED response and does not prove that this call was a replay. The shared values are defined once in `openbank-client-transaction` (`UnsettledOutcome`, #13669), so every rail calling transaction-service uses the same label strings. SWIFT adds its own re-drive and stored-data outcomes (`redrive-exhausted`, `bad-data`, `redrive-error`, `late-completion`) as a separate extension type; they are registered at zero alongside the shared five.

Settlement requires HTTP 201, a COMPLETED transaction with an id, and a match to the submitted booking fields. Other outcomes do not prove booking completion; independent ACK/reject callbacks may change the business status. Preserve the existing `swift-settlement-<messageId>` key during investigation: a 409 or an uncertain response is not proof of a completed booking. Establish the transaction outcome through approved reconciliation tooling before selecting a corrective action; do not rotate the key or use a new booking POST as a lookup. transaction-service still has no public lookup by idempotency key; the runbook reads its database. The unsettled-booking alert is described below.

### Outbox lag / events not flowing

1. Count pending: `SELECT count(*) FROM swift_outbox WHERE status='PENDING'`.
2. Inspect failures: `SELECT event_id, attempt_count, last_error FROM swift_outbox WHERE status='FAILED'`.
3. Check dispatcher logs for `SwiftOutboxDispatcher` (circuit-breaker open?) and Kafka broker reachability.
4. The dispatcher runs every 5s with `concurrentExecution = SKIP`; a stuck publish trips the breaker (opens after 10 calls at 0.5 failure ratio, 5s delay).

### Flyway checksum mismatch on startup

Symptom: `FlywayValidateException`. Cause: an applied migration was edited. Fix: set `QUARKUS_FLYWAY_REPAIR_AT_START=true`, restart, then remove the flag once settled. Never rewrite applied migrations.

### Missing `swift_outbox_seq`

Symptom: outbox INSERT fails with `relation "swift_outbox_seq" does not exist`. Cause: `V3` not applied. Fix: ensure migration V3 ran; covered by the CI gate `hibernate-sequence-guard`.

### Idempotency key conflict

A repeated submit with the same `idempotencyKey` returns the existing message. A `409` indicates a duplicate key with a conflicting payload — do not retry; fix the client or use a new key.

### MT103 held after a possible scheme send

Before an MT103 is handed to the scheme, the service commits `scheme_dispatched_at`. A `VALIDATED` message with that column set may already have been sent. The service never submits, rejects or books it on its own, and `ack` and `reject` answer 409. `SwiftMessageDispatchHeld` fires after 15 minutes. `GET /api/v1/swift/{id}` returns `schemeDispatchedAt`.

It ends by an action of **two people with evidence from the scheme**: one records the answer, a different one approves it ([03 — API](./03-api.md)). The manual database change below is only for when that action is not available. Either way keep a ticket with the message id, the scheme's written answer or settlement report and both people.

```sql
-- swift-service-db, read-only.
SELECT id, transaction_reference, currency, amount_minor_units, value_date, created_at, scheme_dispatched_at,
       booking_redrive_stopped_at, booking_redrive_stop_reason, booking_proven_at
FROM swift_messages
WHERE message_type = 'MT103' AND status = 'VALIDATED' AND scheme_dispatched_at IS NOT NULL
ORDER BY scheme_dispatched_at;
```

**1. Ask the scheme.** Search its settlement report by the transaction reference, amount and date, or ask its operator. "Not in the report yet" proves nothing. Only a report that covers the whole period after `scheme_dispatched_at`, or a written answer, proves that the message was not received. Never send again to find out.

**2. Record the answer.** `POST /api/v1/swift/{id}/dispatch-resolutions` with `SENT`, `NOT_SENT` or `REFUSED` and the evidence reference. Both accounts need the claim `person_id`, and the second one a second factor. If the service answers that the person who created the message is not known, use the manual change below. A second person checks the evidence and approves with `PATCH …/{resolutionId}`.

- Before approving `SENT` or `NOT_SENT`, check that nobody booked or sent this payment by hand, search the ledger for a manual entry, and confirm with `noManualBooking: true`. The service searches the account's debits itself. `ALREADY_DEBITED`: do not book or resubmit, reconcile with finance. It also fires for an unrelated debit of the same amount. The answer lists the transactions: if each of them is proven to be another payment, the second person approves again and names them in `unrelatedDebits` with the reason. A debit that carries the message id cannot be named. `DEBIT_CHECK_UNAVAILABLE`: check transaction-service and its policy grant `transaction.search`, then try again.
- After `NOT_SENT` the sweep checks and submits the message within a minute, or rejects it unsent when its value date is more than one business day old by the calendar of its currency (`openbank.swift.debtor-standing-retry.value-date-past-tolerance-business-days`; currencies other than EUR and CZK only skip weekends). If the sweep or scheme submission is off, nothing picks it up.
- A 409 about a stopped booking means that somebody is handling it by hand. Follow [runbook 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking).

**2b. Only without the action: the manual change.** `booking_redrive_stopped_at` must be NULL for the statement (a) below; if it is set, use the transaction further down instead. Run exactly one of the two statements below as the application owner and expect `UPDATE 1`. On `UPDATE 0` stop and read the row again.

**Before (a), check that the customer has not been debited yet.** Look up `swift-settlement-<messageId>` in transaction-service (query in [runbook 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking), step 1), and search the ordering customer's account from `scheme_dispatched_at` onwards for a debit with this amount, currency or reference under any other key, including manual ledger entries. Record both results in the ticket. If there is a debit under another key, do not run (a) and do not clear the stop: reconcile with finance. The stop reason does not prove that nobody booked by hand.

```sql
-- (a) The scheme ACCEPTED it.
UPDATE swift_messages
SET status = 'SENT', booking_first_due_at = scheme_dispatched_at, booking_clock_covered = TRUE,
    updated_at = now(), version = version + 1
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'VALIDATED'
  AND scheme_dispatched_at < now() - interval '15 minutes';

-- (b) The scheme REJECTED it, or PROVABLY has no such message.
UPDATE swift_messages
SET scheme_dispatched_at = NULL, debtor_standing_next_at = now()
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'VALIDATED'
  AND scheme_dispatched_at < now() - interval '15 minutes';
```

**3. Finish it.**

- After (a) the settlement re-drive books the message within a few minutes, under its usual key and without calling the scheme. Check that it is `COMPLETED` and `booking_proven_at` is set. If not, continue with [runbook 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking). The manual change publishes no `SENT` event; `COMPLETED` is published as usual.
- After (b), while scheme submission and the debtor standing retry are switched on, the sweep picks the message up within a minute and, because it is older than 15 minutes, rejects it unsent with `TECHNICAL_ERROR` and publishes the event. Check that it is `REJECTED`. If either is off (`SWIFT_SCHEME_SUBMISSION_ENABLED`, `SWIFT_DEBTOR_STANDING_RETRY_ENABLED`), no sweep runs: call `POST /api/v1/swift/{id}/reject` with a neutral reason instead. The customer may then submit the payment again as a new one.

**If `booking_redrive_stopped_at` is set,** the booking does not start after (a). With the reason `operator-ack` or `operator-reject` the stop on a `VALIDATED` message belongs to an operator decision that was refused. These two reasons alone do not make it safe to clear the stop: somebody may have booked by hand afterwards, and step S1 of runbook 0032 then changes nothing and records no ticket. Clear the stop only when the reason is one of these two, `booking_proven_at` is NULL and the debit check above found nothing under another key. In every other case leave the stop and follow [runbook 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking). This is the only exception to its rule never to re-arm a stopped message. Run both changes in one transaction, under one approval:

```sql
-- Expect UPDATE 1 from BOTH statements. Otherwise run ROLLBACK instead of COMMIT.
BEGIN;

UPDATE swift_messages
SET booking_redrive_stopped_at = NULL, booking_redrive_stop_reason = NULL
WHERE id = '<messageId>' AND booking_redrive_stop_reason IN ('operator-ack', 'operator-reject')
  AND booking_proven_at IS NULL AND booking_waived_at IS NULL;

UPDATE swift_messages
SET status = 'SENT', booking_first_due_at = scheme_dispatched_at, booking_clock_covered = TRUE,
    updated_at = now(), version = version + 1
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'VALIDATED'
  AND scheme_dispatched_at < now() - interval '15 minutes';

COMMIT; -- ROLLBACK; unless both returned UPDATE 1
```

**The manual change cannot resubmit the message.** Without `release_window_started_at`, which only the action sets, the sweep never sends a message older than 15 minutes. Always set both columns as in (b): with `debtor_standing_next_at` NULL nothing would pick the message up.

A failure that proves nothing was sent, such as a refused connection or an open circuit breaker, is not a hold. The claim is cleared and the next check is scheduled in one write, so the message is checked and submitted again within the bounded retry below. If the scheme stays unreachable, the message is rejected with `TECHNICAL_ERROR`. Any other failure, such as a timeout, keeps the claim. This proof holds only while the scheme client follows no redirect; do not enable `follow-redirects` for it.

A message whose content does not fit the scheme's format, for example without the ordering customer's name, is rejected at once with `MESSAGE_NOT_VALID`. Nothing was sent, and the same content would fail again. When the format check itself fails, the message is not judged by it: it stays `VALIDATED` and unsent, starts over with all its retries, and `SwiftMessageCheckFailed` reports the fault of this service.

### MT103 stopped by sanctions screening

A hold is stored in `swift_screening_cases` together with a `PAYMENT_HELD` event in the outbox. aml-service opens the case from that event (channel `payment-held-in`, switched on by `AML_PAYMENT_HELD_CONSUMER_ENABLED` in its manifest) and reports it on `openbank.aml.events`. Until it does, swift-service sends the same event again after 5, 15, 35 and 75 minutes and then every hour. The event has the same case key, so there is only ever one case. Two compliance analysts decide such a case, one proposes and another confirms, and neither may be the person who created the message. If the token of that person named no person id, the case cannot be cleared, only `BLOCKED`, or an operator rejects the message.

**Before the first decision, check the identity provider:** each analyst needs a `person_id` claim, two of them with different values, and the person who created the message needs a third one. The one who confirms also needs a second factor that the token reports in `amr` (`otp`, `mfa`, `hwk`, `swk`, `sc`, `fido` or `webauthn`). For a held submission two operators need the claims: the one who decides must be a person other than the proposer and the creator, and needs the second factor. Without these claims the service answers 409, every hold stays, and the only way out is a rejection. An operator can reject a held message alone, which never sends it, but cannot acknowledge it.

A rejection by screening opens its case directly, for information. If that fails it is tried again after 1, 2 and 4 minutes and then every 15 minutes until it is open (`openbank.swift.screening-case-retry.*`).

The decision on the case arrives on `openbank.aml.events` and counts only with the key of the stored hold and the origin `PAYMENT_HOLD_INTAKE`:

| Decision | Held message |
|---|---|
| `CLEARED` | Goes through screening, the account check and the claim again within a minute. The case lists every list entry that sanctions-service returned for both names, and clearing it clears all of them. A list that is too long for the case, or not confirmed as complete, cannot be cleared. A new or changed finding ends the clearance and stops the message again. With a value date more than one business day old it is rejected unsent. |
| `BLOCKED` | `REJECTED`, reason `SANCTIONS_HIT`. |
| anything else | Stays held. |

- `SwiftScreeningHoldWaiting`: the oldest hold is older than two hours. Ask compliance to decide the case. If it is decided, look at the consumer group `swift-service-screening-decisions` and the topic `openbank.dlq.swift-service.screening-decisions-in`. Replaying a record is safe, because only the first decision counts.
- `SwiftScreeningHoldNotClearable`: a hold that nobody can clear; the first line of the case gives the reason. `CLEARED` releases nothing here: the names are screened again, and what is then found becomes a new case. If that one cannot be cleared either, reject the message: compliance decides `BLOCKED`, or an operator calls `POST /api/v1/swift/{id}/reject`.
- `SwiftScreeningCaseNotOpened`: a hold or a rejection has had no case for more than 10 minutes. For a hold check, in this order: the intake of aml-service is on, `openbank.dlq.aml.payment-held-in`, and `openbank.dlq.swift-service.screening-decisions-in`. If the case exists and only its report was lost, replay that record, or decide the case, which ends the alert too. For a rejection check aml-service. A held message that an operator has rejected no longer counts here, but its case is still asked for.
- `SwiftScreeningMetricsAbsent`: the ages are not measured.

No alert, sweep or decision touches a `VALIDATED` message without a stored stop.

**Rollout order:** the Kafka topic for the dead letters and the grants of the KafkaUser, and the transaction-service policy with `transaction.search` for `service-account-openbank-swift`, must be live before this version. So must the aml-service version that opens SWIFT holds and reports them, with its intake (`AML_PAYMENT_HELD_CONSUMER_ENABLED`) switched on. Without the first the consumer cannot start reading; without the second `SENT` cannot be approved. The sanctions-service version that sends `truncated` goes live after this version and after the domestic-payment version that reads `truncated`. A message held for a match can be cleared only when sanctions-service confirms its list as complete. Otherwise it waits or is rejected, and `SwiftScreeningHoldNotClearable` reports it. There is no bulk release: every held message needs its own decision by two people, so plan the staff for it.

## Bank-own transfers released by treasury

Treasury's `treasury.payment.released.v1` (channel `treasury-payments-in`) becomes one bank-own
transfer per payment, sent as pacs.009 on the route the release names; its status is published on
`openbank.swift.institution-transfers`. A release whose value date is more than
`institution-transfer.value-date-past-tolerance-days` in the past is refused (DT01). A transfer is
never resubmitted blindly and a known one is never rejected: an ambiguous submission is resolved by
asking the scheme by UETR. The resolution sweeper (`institution-transfer.resolution.*`: `every`,
`initial-delay`, `min-age`, `batch-size`) asks about unknown submissions and SENT transfers older
than `min-age`. A record the consumer cannot process is dead-lettered by the channel configuration.

## Tests & coverage

- Tests: `SwiftServiceTest`, `SwiftMessageTest` (Quarkus JUnit5, AssertJ, MockK).
- Coverage: Kover line floor **40%** (money-path baseline, ratchet-only, per `rules.yaml`); raise as tests land toward the 70% money-path target.

## Deploy / release

- **Release axis:** release-please owns `version.txt` (currently `0.2.0`); never hand-edit. Conventional Commits drive the changelog.
- **API axis:** `openapi.yaml: info.version` (1.0.0) bumped independently from the OpenAPI diff.
- CI is path-scoped (only changed services build). CD via ArgoCD on image-tag bump.
- **Money-path:** every PR needs 2 approvals + the maintained [threat model](../../../../docs/threat-models/openbank-swift-service.md).

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Outbound booking clock (#13623)

The generated response's nullable internal `targetAccountId` must match the submitted null.
An otherwise matching completed response naming an internal destination is an unsettled
`mismatch`, not proof of this external SWIFT booking. An omitted or explicitly null destination
continues to be accepted when all other booking fields match (#13217).

Accepted MT103 submission commits the first booking-due timestamp with SENT and its existing
status event before calling transaction-service. A missing ordering account also leaves this
obligation pending. Only the existing strictly matched 201 COMPLETED response with a transaction
identity can commit local booking proof together with COMPLETED and its status event. A concurrent
ACK/rejection or revision change refuses stale completion; it does not overwrite the callback.
An unresolved local proof can therefore coexist with a provider that actually booked. Reconcile
the original `swift-settlement-<messageId>` key; no new financial retry or replacement key is added.

`openbank_payment_booking_tracked_pending_oldest_age_seconds{rail="SWIFT"}` is the oldest
tracked pending local-proof age, a lower bound. It remains numeric even when
`openbank_payment_booking_unknown_coverage{rail="SWIFT"}` reports uncovered legacy/bypassed MT103 rows.
The query does not filter by business status: ACKNOWLEDGED/REJECTED does not prove ledger booking.
Startup before a successful query is NaN; a known empty tracked set is zero, independently of
unknown coverage. Query failure retains the cached timestamp so age continues advancing and
records no workflow success. Nullable migration columns do not invent historical due times.
`SwiftBookingUnsettled` alerts on it (30m, below); the re-drive below retries tracked obligations only; no public API or automatic historical repair is introduced.

### Unsettled booking alert (#13623)

`SwiftBookingUnsettled` fires when the oldest open MT103 booking clock is older than 30 minutes (`openbank-infra/gitops/components/payments/prometheus-rules-unsettled.yaml`, tested by `openbank-infra/tests/promtool/payment_unsettled_alerts_test.yaml`). swift-service makes one transaction-service call per accepted message; anything unproven is then re-driven by the sweep below, and the age is still the signal that reaches an operator if the re-drive cannot prove it either. That includes a message with no ordering account id or an unparseable value date, which the outcome counter never sees. The remedy (query transaction-service by key, then reconcile or reverse) is the SWIFT section of `docs/runbooks/0032-payment-rail-unsettled-booking.md`. `ack`/`reject` do not close the clock and must not be used to silence the alert.

### Settlement re-drive (#13686)

`SwiftSettlementRedriveScheduler` runs every 60 s and re-drives each MT103 that is `SENT` with an open booking clock (`booking_first_due_at` set, `booking_proven_at` null) and at least `openbank.swift.settlement-redrive.min-age` (2 min) old. It calls transaction-service again under the same `swift-settlement-<messageId>` key with the request rebuilt from the stored message, so the value date is the MT103's 32A date, never today's. It never resubmits to the scheme. Concurrent sweeps cannot both call: each message is claimed with a token and a 2 min lease by one conditional UPDATE, and every later write is conditional on that token. An unproven attempt is counted in `booking_redrive_attempts` and waits `min(2 min * 2^(n-1), 1 h)`; after 10 attempts the message is marked `booking_redrive_exhausted_at`, `openbank_payment_unsettled_total{rail="SWIFT",outcome="redrive-exhausted"}` increments, and the open clock keeps `SwiftBookingUnsettled` firing. A stopped sweep is caught by `WorkflowLivenessStale` (`swift-settlement-redrive`). Switch: `SWIFT_SETTLEMENT_REDRIVE_ENABLED` (default `true`). A message an operator already acknowledged or rejected is not `SENT` and is never re-driven; it needs the runbook. A stored `FAILED` or mismatched answer comes back the same on every attempt, so the re-drive exhausts on it; the runbook is the remedy there too. The alert (30 min) can fire while the re-drive is still live (10 attempts span about 6 h), so any manual remediation starts with the runbook's four-eyes stop (`booking_redrive_stopped_at`, refused while a re-drive holds a live claim); the sweep never claims a stopped message. `ack`/`reject` stop the re-drive too, answer 409 while a claim is live, and leave the booking clock open. Unparseable stored value dates are counted as `outcome="bad-data"` and exhaust at once; one message's database error is counted as `outcome="redrive-error"` and the sweep continues. A stop does not cancel a call already in flight: a re-drive stalled past its lease can still book after it, which records the proof and counts `outcome="late-completion"`. So any manual booking must use the same `swift-settlement-<messageId>` key, after reading transaction-service for it. A message that owes no debit (e.g. rejected after ACSC) is closed by the runbook's four-eyes waive (`booking_waived_at`, reason, approver), which removes it from the age gauge, the alert and the sweep; the service never writes it.

A validated late booking after an operator ACK/REJECT retains its transaction proof without replacing that decision or emitting a COMPLETED event. It is reported as `late-completion`; reconcile the existing same-key transaction. A waiver requires a complete timestamp, nonblank reason and approver, never partial NULL evidence.

## Payment type on pacs.008 (#13663)

The SWIFT cover-payment adapter explicitly leaves the shared builder's optional payment-type
block absent. A cross-border cover payment must not claim the EPC SEPA service level merely
because it uses the same XML builder. The no-block message remains unchanged; this library
compatibility update does not change the settlement booking, callbacks or re-drive policy.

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

## Debtor standing before an MT103 release (#15724)

Right before an MT103 is claimed for the scheme, the service asks account-service
(`GET /api/v1/accounts/{accountId}`, mTLS on 8443, own machine identity) whether the ordering
customer's account may be debited.

| Answer | Result |
|---|---|
| ACTIVE and `standing.mayDebit = true` | The message is claimed and submitted. |
| `standing.mayDebit = false`, a status other than ACTIVE, or an unknown account (404 with the code `ACCOUNT_NOT_FOUND`) | `REJECTED`, reason `PAYMENT_NOT_EXECUTED`. Not sent, not booked. |
| No usable answer: unreachable, any other 404, incomplete response, restriction data not current | Stays `VALIDATED`, unsent, and is checked again. |

`SwiftDebtorStandingRetryScheduler` checks waiting messages again after 1, 2 and 4
minutes (`openbank.swift.debtor-standing-retry.*`), sanctions screening included. After the last
one, about 7 minutes in, the message is `REJECTED` with reason `TECHNICAL_ERROR`, and the customer
may submit the payment again. The same happens without another check when a message is older than
15 minutes, for example because the sweep was stopped. `PAYMENT_NOT_EXECUTED` never says why the
account may not be debited. The metric counts the outcomes: `openbank_swift_debtor_standing_total{outcome}` with `allowed`, `refused`,
`unavailable`, `exhausted`, `submission-reopened` (the scheme was not reached), `message-check-failed` (the format check failed) and `retry-error`. Alerts: `SwiftDebtorStandingUnavailable` and
`SwiftDebtorStandingExhausted`. The first one fires at the second missing answer or unreached scheme, about 3 minutes after the
first, so it comes before the rejection.

**Rollout order:** the account-service policy that grants `service-account-openbank-swift` the action
`account.read` must be live before this version of swift-service. Without it every account read is denied,
and every MT103 is rejected with `TECHNICAL_ERROR` after about 7 minutes. Keep the grant in place until
the last pod of this version is gone when rolling back.

**Before a rollback to a version older than #20387:** stop MT103 dispatch to the scheme and wait until every
pod runs with it stopped. The outbox keeps running. Then redeploy the older version and keep dispatch stopped
while it runs. Otherwise roll forward. A rollback that removes only the customer notice does not need this;
follow the steps in the notice section. A rollback past both needs both: first the notice steps, then these.

Deploy this version only after account-service with #20383 is live and its answer for a normal account has
been verified to report `mayDebit=true`. Until then do not deploy it.

Order with sanctions-service: the swift-service version that reads `truncated` goes live first, then the
sanctions-service version that sends it.

An MT103 is stored together with its first retry time (`debtor_standing_next_at`, 5 minutes ahead), so a
message whose release broke off, for example in a restart, is picked up by the same sweep. A `VALIDATED`
message with NULL there is held for another reason, or is older than this check, and is never picked up. A message with
`scheme_dispatched_at` set is never checked, retried or rejected by this. Bank-own transfers
(pacs.009) debit no customer account and are not checked.

An MT103 without `orderingCustomerAccountId` is refused with 400.

## Customer notice after a rejection (#15724)

A payment submitted through customer-edge carries the customer's party id. When it is rejected because
of the account check, because that check got no answer, because the scheme format does not allow its
content, or by the scheme, the rejection and a notice request commit in one transaction. That includes a
refusal of the scheme that two people recorded for a held message. The outbox sends the request to `openbank.notification.requests`
(template `TRANSACTION_FAILED`, one neutral text). `CustomerRejection` decides which rejections are
announced. Screening rejections, a `BLOCKED` case and an operator's own rejection are not.

- One notice per payment: only the write that rejects the message creates the request, and
  notification-service drops a repeated `deduplicationKey` (the message id).
- No notice for a message without a party id: submitted by staff or another service, or stored without one.
- The rejection does not depend on Kafka. If the topic grant is missing, the row is retried and then
  goes `DEAD`, and `SwiftOutboxDeadLettered` fires. Fix the grant and requeue the row.

`openbank.swift.customer-notice.enabled` (`SWIFT_CUSTOMER_NOTICE_ENABLED`) is **off by default**, and while
it is off no notice row is written. Deploy in this order:

1. Apply the Kafka grant.
2. Deploy the version with the switch off and wait until every pod runs it.
3. Turn the switch on in a separate deployment of the same version.

A payment rejected while the switch is off gets no notice, also after it is turned on. Turning the switch
off stops new notices only; rows already written are still sent to the right topic.

**Before a rollback to a version without the notice:** turn the switch off, let that rollout complete, then
check that no unsent notice is left:

```sql
SELECT status, count(*) FROM swift_outbox
WHERE event_type = 'swift.customer-notice.requested' AND status IN ('PENDING', 'FAILED', 'DISPATCHING')
GROUP BY status;
```

Roll back only at zero rows. If they do not drain, for example because the grant is missing, let them run out
of retries: a `DEAD` row is not claimed. Those customers get no notice; the
rejection itself is not affected. Requeue a `DEAD` notice only when every pod runs the version with the notice.

## Independent review of a pending request

**Scope.** `swift.send`.

Check the bound instruction, destination and message type. Verify transmission separately in the service’s delivery record.

Use `/api/v1/swift/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `swift.approval.read` and
PATCH with `swift.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.swiftDisposition` prepares the vote. Its staff session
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
