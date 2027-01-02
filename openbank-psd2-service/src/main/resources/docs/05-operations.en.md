# Operations

## Build & run

```bash
# Build (locally) — fast-jar (never uber-jar)
./gradlew :openbank-psd2-service:quarkusBuild -Dquarkus.package.jar.type=fast-jar

# Run dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-psd2-service:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build
```

The image is assembled by `.github/workflows/Dockerfile.deploy` from a host-side fast-jar: it copies the `quarkus-app/` layout into the `openbank-golden-runtime` base (Temurin 25 jlink + CDS on distroless/cc, glibc; ADR-0410), runs as a non-root `openbank` user (uid 100 / gid 101), and starts with `-XX:+UseZGC`. It `EXPOSE`s `8107`.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/open-banking/v2/...` | 8107 | Open Banking AIS / PIS / consents (TPP-facing) |
| `/open-banking/v2/...` | 8443 | the same over TLS 1.3 with a TPP client certificate, when a server certificate is configured |
| `/open-banking/sandbox/v2/...` | 8107 | sandbox fixtures (no auth) |
| `/open-banking/docs` | 8107 | Swagger UI |
| `/api/v1/info` | 8107 | service / build metadata |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/health` | 8085 | liveness + readiness (`smallrye-health`, root-path `/q`) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management interface is enabled on a separate port (`quarkus.management.port=8085`, `host=0.0.0.0`, `root-path=/q`). OpenTelemetry OTLP traces export to `:4317`.

## Configuration

| Setting / env | Default | Purpose |
|---|---|---|
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | service OIDC client secret — **override in prod** |
| `TPP_REGISTRY_SERVICE_URL` | `http://localhost:8108` | tpp-registry REST client base URL |
| `quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers` | `localhost:29092` | Kafka brokers |
| `quarkus.redis.hosts` | `redis://localhost:6379` | idempotency cache |
| `quarkus.oidc.auth-server-url` | `http://localhost:8080/realms/openbank` | Keycloak realm |
| `openbank.psd2.idempotency-ttl-seconds` | `86400` | idempotency cache TTL |
| `OPENBANK_PSD2_SANDBOX_TPP_CA_ENABLED` | `false` | lets the service start with the CA of synthetic TPPs in its trust store; **sandbox only** |
| `OPENBANK_PSD2_PAYMENT_INITIATION_ENABLED` | `false` | payment initiation by third parties; only `true` switches it on. While off, a new payment answers `503`, nothing is sent to a payment service, and account information and consents work. Preconditions: customer payment limits apply to these payments, stored payment orders are deleted automatically after their retention period, and access and erasure requests about them can be answered |
| `OPENBANK_PSD2_SEPA_INITIATION_ENABLED` | `false` | needed besides the switch above for `sepa-credit-transfers` and `instant-sepa-credit-transfers`; only `true` switches it on. Preconditions: the SEPA payment services can route a payment without the creditor bank's BIC, or psd2 supplies it; both services have a TLS listener, and the deployment sets `SEPA_PAYMENT_SERVICE_URL` and `SEPA_INSTANT_SERVICE_URL` to it |
| `OPENBANK_PSD2_FUNDS_CONFIRMATION_ENABLED` | `false` | confirmation of funds for card issuers; only `true` switches it on. While off, a question and a new consent for it answer `503`. Precondition: the app explains this kind of consent to the customer |
| `OPENBANK_PSD2_FUNDS_MAX_QUESTIONS` | `30` | per consent in 24 hours: questions about funds (1 to 100); any other value stops the start |
| `OPENBANK_PSD2_FUNDS_MAX_NARROWING_REFUSALS` | `3` | per consent in 24 hours: answers "no" to a smaller amount than before (1 to 10); any other value stops the start |
| `openbank.rate-limit.max-concurrent-requests` | `100` | concurrency cap |
| `openbank.outbox.poll-interval` / `initial-delay` | `5s` / `5s` | outbox dispatcher cadence |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build provenance surfaced in `/api/v1/info` |

**TPP trust store:** An issuer added to or removed from the trust store takes effect only after a restart; the server certificate is reloaded hourly.

Resilience knobs live under `openbank.resilience.{circuit-breaker,retry,timeout}` and the topic mapping under `mp.messaging.outgoing.psd2-payment-events-out` (topic `openbank.psd2.payment.events`, String serializers).

Security response headers are set globally (`X-Content-Type-Options`, `X-Frame-Options: DENY`, CSP `default-src 'self'`, HSTS, `Referrer-Policy`, `Permissions-Policy`). CORS is restricted to `http://localhost:3000` with the Open Banking header allowlist (`Consent-ID`, `Idempotency-Key`, `TPP-*`, …).

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC up.
- **Readiness:** `/q/health/ready` — Kafka producer + Redis connectivity (no business DB to gate on beyond the outbox).

## Serverless tier (ADR-0057)

PSD2 is an **external-facing, TPP-driven** surface with bursty, latency-sensitive traffic and a fail-closed consent dependency. Under the scale-to-zero workload tiers (see [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md)) it should be classified to keep a warm minimum replica during business hours to avoid cold-start latency on TPP calls; the exact tier assignment is driven by the FinOps classifier (TBD — confirm against the live classifier output, not hard-coded here).

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | `up{service="openbank-psd2-service"}` |
| Latency p95 AIS GET | < 150 ms | `http_server_requests_seconds{quantile=0.95}` (incl. consent validate + downstream read) |
| Latency p95 PIS POST | < 400 ms | includes account and payer lookup and the request to the PSU |
| Outbox lag | < 10 s | age of oldest `PENDING` row (poll interval 5 s) |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### TPP getting 503 SERVICE_UNAVAILABLE

Cause: `tpp-registry` circuit breaker open or registry unreachable.
1. Check tpp-registry health and reachability from the pod (`TPP_REGISTRY_SERVICE_URL`).
2. Inspect logs for `TPP registry circuit open` / `authorization failed`.
3. The breaker auto-recovers after the configured delay (5 s) once the registry is healthy; no manual reset needed.

### TPP getting 401 CONSENT_INVALID unexpectedly

Cause: `consent-service` returned not-valid, the consent was given to another TPP, or the account is outside it. An outage gives `503`, not `401`.
1. Compare the consent's grantee with the TPP identity in the request.
2. Verify the consent scope matches the operation (`ACCOUNTS_READ` / `BALANCES_READ` / `TRANSACTIONS_READ` / `*_INITIATE`).
3. Confirm the consent is not expired (capped at 90 days at creation).

### Payment initiation switched off or on

A switch takes effect after a restart. While payment initiation is off, approvals are not spent and nothing is sent or sent again. A payment the payer has not approved stays `RCVD`. One approved but without a known result stays `PDNG`; an earlier attempt is still looked up. One already sent keeps reporting its real status. When it is switched on again, a payment whose approval has expired meanwhile ends as `RJCT`.

SEPA products: psd2 sends no BIC, and the SEPA payment services reject such a payment with `RC01` after the payer has approved it. While scheme submission is off there (`SEPA_SCHEME_SUBMISSION_ENABLED`, `SCT_INST_SCHEME_SUBMISSION_ENABLED`), an approved payment stays unsent and reads `ACTC` or `PDNG`, never `ACSC`.

### A third-party payment stays PDNG

Its result is unknown. The service looks it up in the payment service every 30 s and sends it again only under the same key.
1. If it does not settle, find the payment in the payment service by the key `psd2-payment:<id>` before any manual step. Never create a second one.
2. An approval is good for one hour, also across midnight. After that the payment is only looked up. If the payment service holds it, its real status is reported. If it holds none and the last attempt is over ten minutes old, the payment ends as `RJCT`. If the lookup fails, the result stays unknown until the lookup works again.
3. `Payment service answered 401/403/409` in the log (ERROR), repeating for one payment, is not cured by repeating the call. `401`/`403`: check the `openbank-psd2` client and the policy of the payment service. `409`: compare the order in the payment service with the one in `payment_initiation`.

### Psd2FundsConfirmationLimitReached

A consent used up one of its limits in the last hour. It can be a customer whose card was declined three times for ever smaller amounts, or an issuer that asks in order to learn the balance.

Per consent in 24 hours the service answers at most `OPENBANK_PSD2_FUNDS_MAX_QUESTIONS` (30) questions and `OPENBANK_PSD2_FUNDS_MAX_NARROWING_REFUSALS` (3) answers "no" to a smaller amount than before. After that every question gets `429` until 24 hours after the first one.

1. The log line `Funds confirmation: the limit of ... is reached` names the consent.
2. Read when it asked from `ais_access` (resource `funds`) for the last days, and the counts of the current 24 hours from `funds_check_window`. Amounts and answers are not kept on purpose. One day at the limit is normal. The limit on several days or for several consents of one TPP, or many questions within seconds, is not.
3. For such a pattern contact the TPP through compliance; the customer's consent can be revoked meanwhile.
4. If ordinary traffic keeps reaching a limit, propose new values with the measured numbers.

**Both defaults are estimates.** Check them against real card traffic: compare the rows per consent and day in `ais_access` (resource `funds`) and the counts in `funds_check_window` with the limits before and after confirmation of funds is switched on.

### Retention job

Once a day (03:40 UTC) it looks at `payment_initiation`, `ais_access` and `consent_authorisation` for records past the retention period.

| Setting | Default | Meaning |
|---|---|---|
| `OPENBANK_PSD2_RETENTION_ENABLED` | `false` | only `true` switches the job on; it then counts |
| `OPENBANK_PSD2_RETENTION_DRY_RUN` | `true` | only `false` lets a job that is on delete |
| `OPENBANK_PSD2_RETENTION_YEARS` | `5` | 5 to 30; any other value stops the start |

1. Switch it on and leave the dry run. After the next run `openbank_psd2_retention_due{table}` says how many records a deletion would remove. No number means that no count has succeeded since the start.
2. Compare the number with a query on the table. Deletion cannot be undone except from a backup, so it needs the approval of the data owner. That approval includes the period itself: ADR-0118 sets none for third-party payment orders, and the five years come from `governance.yaml`.
3. Set the dry run to `false`. Every run deletes at most 100 batches of 500 records per table, oldest first; `openbank_psd2_retention_deleted_total{table}` counts them. Only then does the job report the heartbeat `psd2-retention`.

`openbank_psd2_retention_unfinished{table="payment_initiation"}` counts orders that came in before the period and are still not in a final state. They are never deleted. Find out why each of them is still open before anything else. An order in `AWAITING_PSU` without a `challenge_id` was interrupted before the PSU was asked; nothing was sent for it, and only the same request from the same TPP moves it on. A step that ends such orders is missing and is a precondition for switching payment initiation on.

After a deletion the TPP gets `404` for the status of the order. `SUBMITTED` is final here because this service does nothing more with the order; the payment itself stays in the payment service.

### Outbox lag growing

1. Count pending rows: `SELECT count(*) FROM payment_event_outbox WHERE status='PENDING'`.
2. Check Kafka reachability and the `openbank.psd2.payment.events` topic.
3. Inspect `PaymentEventOutboxDispatcher` logs; the publish path is bulkhead-limited (1) and circuit-broken — a Kafka outage parks rows as `PENDING`/`FAILED` and they retry on the next poll.

### Idempotency replay

A repeated PIS call with the same `Idempotency-Key` (same `tppId`+product) returns the cached `201` with `X-Idempotency-Replayed: true`. This is expected and safe.

## Flyway operations

Migrations are immutable once applied. If a checksum mismatch blocks startup on a live DB, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` temporarily, then remove it once settled (never rewrite an applied migration).

## Deploy / release

- Per-service path-scoped CI builds only changed services. Release is automatic via **release-please** from Conventional Commits — never hand-edit `version.txt` or `CHANGELOG.md`. Current release version: `version.txt = 0.3.0`.
- Image build/push via `openbank-infra/scripts/build-push-service.sh openbank-psd2-service` (host-side `quarkusBuild`, fast-jar). GitOps image tags: on merge conflicts take `--ours` for image lines.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Trace sampling

Head sampling is `parentbased_traceidratio` with the ratio read from
`OTEL_TRACES_SAMPLER_ARG` (set to 0.1 in the gitops env; 0.1 when unset), so about one
new root trace in ten is exported; a request that arrives with a sampled `traceparent`
stays sampled (#17923, ADR-0077). Alerts and SLOs read the Micrometer HTTP metrics,
which count every request regardless of sampling. Tests always record every span:
`openbank-libs-testing` pins `always_on` for the `test` profile.
