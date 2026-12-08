# Operations

## Build & run

```bash
# Build (locally, fast-jar — never uber-jar)
./gradlew :openbank-notification-service:quarkusBuild

# Run dev mode (live reload; OIDC disabled, mailer mocked)
./gradlew :openbank-notification-service:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build
```

Generic image build: `openbank-infra/scripts/build-push-service.sh notification-service` (host-side `quarkusBuild` first, then Docker COPYs `quarkus-app/`).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/notifications/...` | 8112 | read notifications |
| `/api/v1/devices` | 8112 | push device-token registry |
| `/api/v1/ops/dispatch/...` | 8112 | break-glass dispatch control |
| `/api/v1/info` | 8112 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8112 | Swagger UI |
| `/q/openapi` | 8085 / 8112 | OpenAPI spec |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

A dedicated **management interface** is enabled on port **8085** (`quarkus.management`) carrying health, metrics and docs; the business API is on **8112**. (Management is disabled under the test profile.)

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `SLACK_WEBHOOK_ENABLED` | `false` | enable oversight webhook (ADR-0059) |
| `SLACK_WEBHOOK_URL` | (unset) | Slack incoming-webhook URL — injected from Vault, never in git |
| `OPENBANK_NOTIFICATION_WEBHOOK_TEAMS_ENABLED` | `false` | enable Teams oversight webhook |
| `OPENBANK_NOTIFICATION_WEBHOOK_TEAMS_URL` | (unset) | Teams webhook URL — inject from Vault, never in git |
| `OPENBANK_NOTIFICATION_EGRESS_ALLOWED_HOSTS` | `hooks.slack.com,oauth2.googleapis.com,fcm.googleapis.com` | exact comma-separated hosts allowed for Slack, Teams, and FCM egress; add the specific Teams tenant host before enabling Teams |
| `FCM_ENABLED` | `false` | enable FCM push adapter |
| `FCM_SERVICE_ACCOUNT_JSON` | (unset) | FCM service-account JSON (Vault) |
| `FCM_PROJECT_ID` | (unset) | optional, falls back to JSON |
| `APNS_ENABLED` | `false` | enable APNs push adapter |
| `APNS_KEY_ID` / `APNS_TEAM_ID` / `APNS_BUNDLE_ID` | / / `tech.openbank.app` | APNs identifiers |
| `APNS_PRIVATE_KEY` | (unset) | .p8 PKCS#8 EC key (Vault) |
| `APNS_SANDBOX` | `false` | true → APNs sandbox host |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata in `/api/v1/info` |

Push adapters and oversight webhooks are **off by default**. A disabled push adapter returns `SKIPPED` with no egress; it is not an accepted send. A disabled webhook returns false. Credentials are injected at runtime from Vault via ExternalSecret — never committed. Configure the exact Teams tenant host in the egress allow-list before enabling its webhook; an unlisted host is refused without sending a request.

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC. Pod restart on failure.
- **Readiness:** `/q/health/ready` — reactive DB connection. Flyway retries connection 10× at 2 s on startup.

## Serverless / workload tier (ADR-0057)

notification-service is event-driven and bursty (it reacts to upstream events), making it a candidate for the **scale-to-zero / scale-from-zero** workload tiers of [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md). Caveats specific to this service:

- The `@Scheduled` outbox tick (every 5 s) and the persistent Kafka consumer subscription mean it is **not** a pure request-driven HTTP workload — scaling to zero must account for the consumer group keeping a partition assignment. Tier classification is **TBD** pending the FinOps classifier run.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.5% | Prometheus `up{service="notification-service"}` |
| Consumer lag | < 5 s | Kafka consumer-group lag on `openbank.notification.requests` |
| Email/push delivery success | best-effort (not money path) | `notifications.status` distribution |
| Outbox dispatch tick | every 5 s, batch 25 | `NotificationOutboxDispatcher` |
| Error rate (REST) | < 0.5% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Notifications not being delivered

1. Is dispatch halted? `GET /api/v1/ops/dispatch` — if `state=HALTED`, an operator hit the break-glass. Resume via four-eyes (`/resume/propose` + a *different* actor `/approve`).
2. Check consumer lag on `openbank.notification.requests`; check `NotificationConsumer` logs for parse/processing errors.
3. EMAIL stuck `PENDING`/`FAILED`? Verify SMTP (`quarkus.mailer.*`); in dev the mailer is mocked.
   To see which channel holds rows that never got an outcome, read `openbank_notification_pending_stale_by_channel{channel=...}`: the PENDING rows older than 15 minutes, split by channel (`EMAIL`, `PUSH`, `INBOX`, and `OTHER` for a stored channel no longer delivered on, e.g. the retired `SMS`/`IN_APP`). Its channels sum to `openbank_notification_pending_stale`. `-1` means the count query failed, not zero rows. No read of the production table is needed.
   Migration V21 closed PENDING rows that nothing could finish: a retired channel as `FAILED`/`channel_retired`, and any other PENDING row older than 30 days as `FAILED`/`outcome_unknown`. Nothing retries a PENDING row, so an older one is an investigation, not an in-flight send.
4. PUSH `FAILED` with "no active devices"? The party has no ACTIVE `device_tokens`, or FCM/APNs adapters are disabled (then push is a no-op SENT).

### Halt / resume the dispatch loop (break-glass)

```bash
# Halt (single actor)
curl -XPOST .../api/v1/ops/dispatch/halt -d '{"reason":"incident #123"}'
# Resume needs four-eyes:
curl -XPOST .../api/v1/ops/dispatch/resume/propose -d '{"reason":"cleared"}'   # actor A
curl -XPOST .../api/v1/ops/dispatch/resume/{id}/approve -d '{"reason":"ok"}'    # actor B (≠ A) → 422 if A==B
```

### Push tokens being rejected

Provider rejections (`UNREGISTERED` / `BadDeviceToken`) automatically mark the `device_tokens` row `INVALID` so it drops from future fan-out. No manual action needed; a growing INVALID count signals stale client installs.

### Poison message on the topic

An un-parseable payload is logged and acked (it does not wedge the partition). Inspect the logged payload; fix the producer.

## Deploy / release

- Per-service path-scoped CI; release-please owns `version.txt` (currently `0.4.0`) and the changelog from Conventional Commits.
- CI runs tests against an isolated PostgreSQL per test JVM via Testcontainers (#578); Kafka is in-memory in tests (only an `@Incoming` channel), the `@Scheduled` outbox tick is disabled under test.
- CD via ArgoCD on image-tag bump (GitOps); for image-tag merge conflicts take `--ours`.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

### Assistant payment draft notifications

The payment proposal event triggers a push for the intended customer. The push uses localized draft copy and opens the exact proposal in the native OpenBank app. It carries no payment details. Event and recipient deduplication prevents a broker replay from generating a second push. The Kafka consumer identity ships with the service image.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Trace sampling

Head sampling is `parentbased_traceidratio` with the ratio read from
`OTEL_TRACES_SAMPLER_ARG` (set to 0.1 in the gitops env; 0.1 when unset), so about one
new root trace in ten is exported; a request that arrives with a sampled `traceparent`
stays sampled (#17923, ADR-0077). Alerts and SLOs read the Micrometer HTTP metrics,
which count every request regardless of sampling. Tests always record every span:
`openbank-libs-testing` pins `always_on` for the `test` profile.
