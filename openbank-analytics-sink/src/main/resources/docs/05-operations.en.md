# Operations

## Build

```
./gradlew :openbank-analytics-sink:build          # unit-only, infra-free (offline-buildable)
./gradlew :openbank-analytics-sink:build -PwithDocker   # also runs Docker-backed adapter ITs
./gradlew detekt ktlintCheck koverVerify build     # the local gate before a PR
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

- **Tech:** Kotlin / Quarkus 3 LTS / JDK 25 (`jvmToolchain(25)`). Deps: SmallRye Reactive Messaging (Kafka), SmallRye Health, Micrometer/Prometheus, OpenTelemetry, OIDC, Scheduler, Fault Tolerance, kotlinx-coroutines.
- The default `test` task is **unit-only and infra-free** (preserves the offline-buildable promise); the `@Tag("integration")` adapter ITs (ClickHouse / Vault / Apicurio / S3) self-skip without Docker and run only with `-PwithDocker`.
- **SBOM:** CycloneDX (`cyclonedxBom`, schema 1.5, runtime classpath).

> **Dockerfile note:** `openbank-analytics-sink/Dockerfile` is a declaration stub. The stub does not build the service; the pipeline reads its `EXPOSE` line.

## Configuration (env)

All external dependencies are **opt-in** via env, defaulting to offline no-op/logging bindings:

| Concern | Key env vars | Default |
|---|---|---|
| Sink target | `ANALYTICS_SINK_TYPE` (`clickhouse`), `CLICKHOUSE_URL/DB/USER/PASSWORD` | LoggingAnalyticsSink (offline) |
| Reconciliation | `ANALYTICS_RECONCILE_CRON` (`0 30 2 * * ?`), `ANALYTICS_RECONCILE_SOURCE_BACKEND` (`http`), `..._ENDPOINTS` | warehouse-only, no source |
| Backfill | `ANALYTICS_BACKFILL_CHUNK` (`PT24H`) | — |
| Schema governance | `ANALYTICS_SCHEMA_BACKEND` (`apicurio`), `ANALYTICS_SCHEMA_KNOWN`, `ANALYTICS_SCHEMA_STRICT` | config catalogue, gate open |
| Erasure | `ANALYTICS_ERASURE_BACKEND` (`vault`), `ANALYTICS_VAULT_*` | NoOpCryptoErasure |
| Customer MCP ingest | `ANALYTICS_MCP_INGEST_ENABLED` | `false`; startup guard requires Vault + durable ClickHouse bindings when on |
| WORM | `ANALYTICS_WORM_BACKEND` (`s3`), `ANALYTICS_WORM_S3_*` | mirror/logging |
| Residency | `ANALYTICS_RESIDENCY_REGION` (`eu-north-1`), `..._ALLOWED`, `..._ENFORCE` (`true`) | enforced |
| Auth | `OIDC_CLIENT_SECRET` | dev placeholder (blocked in prod) |

## Deploy & FinOps tier

- **Off the request path** (asynchronous Kafka consumer + low-traffic operator REST), so this service is a **scale-to-zero candidate** under ADR-0057. The FinOps classifier reads measured signals (Kafka consumer lag + active fraction, HTTP idle ratio, CPU/replica utilisation) and recommends a tier; the lever back to `min>0` is a measured p95 SLO miss. Tier is **unclassified/declared in CI**, not hand-asserted (TBD pending classifier output).
- **Guardrail:** when scaled to zero, Kafka consumer lag must be drained within the RPO; the `AnalyticsSinkConsumerBacklog` alert (below) reports a sink that is not draining.

## Health probes

- **Readiness:** there is no ingest-specific readiness check, on purpose (#19268). The previous one read the age of the last event (`now - occurredAt`) and the quarantine count. Event age is the age of *one* event: a replayed or late event made it huge on a fully caught-up sink and took the only replica to `0/1` until a restart, while a sink that had stopped consuming kept its last small value and stayed Ready. The quarantine count never decreases within a process. Readiness answers "can this pod serve and ingest"; staleness and quarantines are alerts (below). The values are the gauges listed under Telemetry. A regression test (`AnalyticsSinkBootSmokeIT`) ingests an old event and a large quarantine count and requires `/q/health/ready` to stay 200.
- **Stalled or lagging sink (alert, not a probe):** `AnalyticsSinkConsumerBacklog` (`prometheus-rules-analytics-sink.yaml`) fires when the consumer-group lag of `analytics-sink` (and the fallback group `openbank-analytics-sink`) did not reach zero at any point in 30 minutes, or when the `analytics-sink` group as a whole reports no lag series while the Kafka exporter is up (a single missing partition is not detected). It does not fire for a ClickHouse outage, which shows as DLQ growth. A quiet period (lag exactly zero) never fires it. It uses the broker's own `kafka_consumergroup_lag`, not event age or time since last ingest.
- **Quarantined records (alert):** `AnalyticsSinkQuarantinedRecords` fires when `openbank_analytics_dead_letter_total` increased in the last 30 minutes (per-process gauge; a restart to 0 is silent, a record after a restart is seen) and clears by itself: about 30 minutes after a new record on a running pod, about 10 minutes when the record was already there at the pod's first scrape (the count and `dead_letter_events` keep the history). It exists because quarantined messages are acked and never reach a Kafka DLQ, so neither consumer lag nor the `DeadLetterTopic*` alerts see them. Counted: unparseable payload, unknown schema, party-bearing event with no party. Not counted yet: the two quarantine paths of the optional MCP channel consumer.
- **Telemetry (reporting only):** `openbank_analytics_ingest_lag_seconds` is the **age of the last ingested event** (`now - occurredAt`, `-1` before the first event). It is not consumer lag and only changes when another event arrives. `openbank_analytics_last_ingest_epoch_ms` is the wall-clock time of the last ingest, and `openbank_analytics_dead_letter_total` counts messages quarantined by this process since start (resets on restart).
- **Liveness:** standard SmallRye Health.
- **Startup:** `DataResidencyValidator` aborts boot if `residency.region` is not on the allow-list (when `enforce=true`).
- **Endpoints:** management port 8086, root-path `/q` (`/q/health`, `/q/metrics`, `/q/openbank/docs`).

## Observability

- **Metrics:** Micrometer → Prometheus (`/q/metrics`).
- **Tracing:** OpenTelemetry OTLP → `http://...:4317`, `service.name=openbank-analytics-sink`.
- **Logs:** JSON console logging (`quarkus.log.console.json=true`) in non-dev.

## SLO (proposed)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target |
|---|---|
| Ingest freshness (consumer-group lag) | zero lag reached at least once per 30 min (`AnalyticsSinkConsumerBacklog` alert) |
| Dead-letter rate | reported by `openbank_analytics_dead_letter_total` and the DLQ topic alerts; readiness does not gate on it |
| Reconciliation drift | 0 unexplained per-aggregate version mismatches at the daily run |
| Availability (operator REST) | best-effort — off the money path |

## Customer MCP rollout, DLQ and rollback

A new Kafka channel is **two deployments**, because Argo applies `analytics-sink-msg-override` before
the new image. Naming a channel unknown to the running image makes SmallRye refuse boot with
SRMSG00071.

1. The consumer change ships the code, `mcp-channel-in` declaration, V18 schema/replay plan, DLQ topic
   and Kafka ACLs with `ANALYTICS_MCP_INGEST_ENABLED=false`. It deliberately does **not** add MCP keys
   to `override.properties`. The ACL covers both `openbank-analytics-sink` (the interim SmallRye
   fallback group) and `analytics-sink-mcp` (the target group).
2. Let an image containing the channel build and deploy. Verify the actual pod/image revision, not
   merely an Argo `Synced` condition.
3. A separate follow-up adds
   `mp.messaging.incoming.mcp-channel-in.group.id=analytics-sink-mcp` and
   `mp.messaging.incoming.mcp-channel-in.auto.offset.reset=earliest` to `override.properties`, then
   verifies that the running consumer joined `analytics-sink-mcp`.
4. Apply/verify V18 and confirm the image was built with `openbank.analytics.erasure.backend=vault`
   and `openbank.analytics.sink.type=clickhouse`. `McpIngestPrerequisite` must find a capable key
   holder/shredder, durable `erased_subjects` and a durable tool-call sink. Only then set
   `ANALYTICS_MCP_INGEST_ENABLED=true` and roll the pod.

There are two different failure stores. A malformed/superseded fact is ACKed after redacted
quarantine (content hash, no original payload). A persistent Vault/ClickHouse dependency failure is
NACKed and SmallRye writes the **original** record to
`openbank.dlq.analytics-sink.mcp-channel-in`, retained for 30 days. That record can contain the raw
party UUID. Inspect/replay it only through an authorised operator process, restore the failed
dependency first, and account for DLQ records before retention expires. Do not replay malformed
quarantine by guessing the redacted body; recover the upstream record instead.

Rollback means setting `ANALYTICS_MCP_INGEST_ENABLED=false` or rolling back the image after draining
or parking in-flight work. Never drop `erased_subjects`, delete Vault keys or purge DLQ evidence as a
rollback shortcut. A warehouse restore must include/reconcile tombstones against independent erasure
evidence before ingest resumes. Removing only the follow-up group override returns the channel to the
fallback group and changes offset ownership; it is not a substitute for disabling ingest.

## Runbooks

- **`AnalyticsSinkQuarantinedRecords` firing:** read `dead_letter_events.error` (usual cause: a producer emitting an unknown or newer schema, or a party-bearing event without a party), fix the producer, then replay `raw_payload` through the normal mapping path.
- **`AnalyticsSinkConsumerBacklog` firing:** check Kafka consumer-group `analytics-sink` lag (`kafka_consumergroup_lag`), that the consumer is assigned partitions, and its topic ACLs; if scaled to zero, ensure the workload woke and is draining. A ClickHouse outage is a different signal: a failed write is retried and then NACKED to `openbank.dlq.analytics-sink.analytics-events-in`, the offset advances and lag stays zero, so it shows as `DeadLetterTopicGrowing` (see `docs/runbooks/dlq-undrained.md`). See `docs/runbooks/analytics-sink-alerts.md`. Readiness stays UP on purpose, so a Ready pod does not mean the sink is draining. A high `openbank_analytics_ingest_lag_seconds` alone is not a fault (a replayed event is old by definition).
- **Dead-letters climbing:** inspect `dead_letter_events.error`; the usual cause is a producer emitting an unknown/newer schema. Once the producer is fixed, an operator replays `raw_payload` through the normal mapping path. For a message that could not be parsed, `raw_payload` holds only its topic, partition, offset and size (`bytes=`): read it from the source topic while that is retained. If `ANALYTICS_SCHEMA_STRICT=true`, also reconcile the schema catalogue (config or Apicurio).
- **Records parked in `openbank.dlq.analytics-sink.analytics-events-in`:** a persistent sink write failure is NACKed and SmallRye writes the original record there (key and value StringSerializer, explicit in `application.yaml`, proven by `AnalyticsEventsDlqIT`), so the stored value is the producer's bytes. Records parked BEFORE that fix carry a value JSON-encoded a second time: if the stored value starts with a quote, unwrap exactly one JSON string layer before any replay, and read the `eventId` only after unwrapping. See `docs/runbooks/dlq-undrained.md`.
- **Reconciliation mismatch:** read `GET /api/v1/analytics/reconciliation/last`; raise a **four-eyes backfill** (`POST /backfill/proposals` → approve by a different operator → execute) to refill the gap; the `backfill_audit` row is the evidence.
- **GDPR erasure request:** `POST /api/v1/analytics/erasure`; expect either a crypto-shred or a documented refusal under statutory hold.
- **Integrity challenge:** re-derive leaf hashes from `bronze_events` and verify they reproduce each `integrity_anchors.merkle_root` (authoritative copy in WORM/S3 Object Lock).

## Warehouse schema replay

The PostSync schema job consumes a generated statement plan, not the historical migration sequence.
Regenerate it with `python3 .github/scripts/clickhouse_replay_plan.py --write` after changing SQL inputs.
Tables and additive columns/indexes precede the final dependency-ordered view definitions. Views are
reconciled with `CREATE OR REPLACE VIEW`, including correction of divergent manual definitions.
The separate campaign supplement must match an exact historical definition and cannot overwrite the
newer authoritative view. CI and FinOps keep their separate table ownership.

Commit the generated ConfigMap and the Job's updated `REPLAY_PLAN_SHA256` together on the
reviewed PR head. The Job includes handwritten deployment settings, so merge train regeneration
may not replace it. If composing a carrier changes the digest, update the PR against current
`main`, regenerate both files and send the new head for review before merging.

Each statement commits independently. Replaying an interrupted plan is idempotent; on a mature
catalog its prefixes preserve the final view definitions. An older-schema upgrade is incremental,
not an atomic cutover. Rollback must retain the safe replay plan or stop schema replay while a
reviewed forward correction is prepared; reverting to the historical replay job reintroduces the
intermediate view downgrade. This plan does not delete tables or business rows.

## Follow-ups (TBD)

- No checked-in `openapi.yaml` + contract test yet (see [03 — API](./03-api.md)).
- No `version.txt` — the service is **not yet a released component** (not in `release-please-config.json`); `build.gradle.kts` pins `0.1.0-SNAPSHOT`.
- Per-service `Dockerfile` remains a declaration stub; the runtime image is assembled by `Dockerfile.deploy`.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Release evidence

The analytics sink reads its build version from `version.txt`. Release Please creates component tags in the form `analytics-sink-v<version>`. The release workflow constructs the CycloneDX SBOM from the exact tagged Gradle source and publishes the signed evidence bundle and official SBOM provenance with the GitHub release. The fleet verifier checks the bundle and source identity. The deployment inventory continues to track the deployed image digest separately.
