# Operations

## Build & run

```bash
# Build (locally)
./gradlew :openbank-sanctions-service:quarkusBuild

# Run dev mode (live reload)
./gradlew :openbank-sanctions-service:quarkusDev

# Docker (from openbank-infra/)
docker compose build sanctions-service
docker compose up -d sanctions-service
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/sanctions/...` | 8123 | Screening REST API |
| `/api/v1/sanctions/lists/...` | 8123 | List configuration API |
| `/api/v1/info` | 8123 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8123 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8123 | OpenAPI spec |
| `/q/swagger-ui` | 8123 | Swagger UI (dev only) |
| `/q/health` | 8123 | liveness + readiness |
| `/q/metrics` | 8123 | Prometheus |

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_HOST` | `localhost` | DB host (in docker: `openbank-postgres`) |
| `POSTGRES_PASSWORD` | `openbank_pgpass_local_dev` | DB password — **MUST be overridden in prod via Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `REDIS_URL` | `redis://localhost:6379` | Idempotency cache |
| `KEYCLOAK_URL` | `http://localhost:8080` | OIDC issuer |
| `QUARKUS_LOG_LEVEL` | `INFO` | per-package: `com.openbank.sanctions=DEBUG` |

⬜ **This does not happen.** There is no `BootstrapVerifier` in `openbank-libs` (`git grep BootstrapVerifier -- '*.kt'` returns 0) — ADR-0017 prescribes one and its own delivery note records that it was never shipped. Startup is therefore not refused on a dev placeholder, because nothing checks for one.

What actually holds the property: `openbank-infra/gitops/components/sanctions-service/sanctions-service.yaml` takes credentials through `secretKeyRef` from ESO/OpenBao (ADR-0007) and carries no placeholder literal. A configuration property, not a boot-time control (#8426).

## Health checks

At startup the shared warm-up calls `/api/v1/sanctions/pending` without credentials to exercise the real unauthenticated security path; it does not fetch pending reviews. Its JSON, optional database, and HTTP steps are best-effort. The startup-warmup readiness check stays DOWN until they finish or the 20-second default cap expires. If first-request latency rises after a rollout, check warm-up step failures and cap warnings in application logs. The selected path is configured by `openbank.warmup.protected-path`.

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — DB connection pool + Kafka producer + Redis.

Probe settings (k8s manifest):

```yaml
livenessProbe:
  httpGet: { path: /q/health/live, port: 8123 }
  initialDelaySeconds: 30
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /q/health/ready, port: 8123 }
  initialDelaySeconds: 10
  periodSeconds: 5
```

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | `up{service="sanctions-service"}` |
| Latency p95 GET | < 80 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST /screen | < 500 ms | includes fuzzy matching + DB write + outbox insert |
| Outbox lag | < 2 s | `sanctions_outbox_pending_age_seconds` |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |
| List freshness | < 24 h | `sanctions_list_last_updated_age_seconds` |

## Runbooks

### Outbox lag growing

1. Check pending count: `SELECT count(*) FROM openbank_sanctions.sanctions_outbox WHERE status='PENDING'`
2. Check Kafka broker reachability: `kcat -L -b kafka:9092`
3. Check dispatcher logs: `kubectl logs -l app=sanctions-service | grep SanctionsOutboxDispatcher`
4. If > 5k PENDING: raise batch size or dispatcher thread count via config map.

### Sanctions list refresh failing

1. Check `sanctions_lists.last_updated_at` for stale timestamps:
   ```sql
   SELECT list_type, last_updated_at, enabled FROM openbank_sanctions.sanctions_lists ORDER BY last_updated_at ASC;
   ```
2. Check for network errors in logs: `kubectl logs -l app=sanctions-service | grep "refresh"`
3. Trigger a manual refresh via API: `POST /api/v1/sanctions/lists/{listType}/refresh`
4. If source URL is unreachable, update it via `PUT /api/v1/sanctions/lists/{id}` with a new `sourceUrl`.

An active refresh holds a per-list PostgreSQL advisory lock and records an active generation in
`sanctions_change_publication`. Every batch and the final publication verify that generation in
their own transaction. Other publishers defer without changing the journal while it is active.
If the owning connection closes, the lock is released but the active marker remains; the next
refresh takes the lock, advances the generation, and supersedes any stale writer. Until then,
publication stays deferred. A failed or empty import keeps its committed batches in the journal
and requests a retry on the next scheduler tick. Background publication remains deferred until a
complete refresh evaluates the retained and new batches together. A storm withholds the change
event and retains the journal for investigation.
If a previous import was incomplete, a later seed fallback or non-entity skip does not count as
that complete refresh: it keeps the journal fenced and requests another retry. A normal seed or
non-entity refresh with no inherited partial import still completes as before.
Waiting for the per-list lock or generation row is limited to 30 seconds. A timed-out refresh
leaves journal evidence intact. The scheduler continues to the other lists and retries pending
publication on its next tick; the import itself runs at its next due time or on a new request.

### Jurisdiction reference data ageing

`sanctions_jurisdictions` is copied from published lists by migration, so it ages without any
error. Three gauges per `source_list` make that visible
(`prometheus-rules-sanctions-jurisdictions.yaml`):

| Series | Meaning |
|---|---|
| `openbank_sanctions_jurisdiction_rows` | active rows; `0` = an expected list that is not loaded (`JurisdictionReferenceDataNotLoaded`, info) |
| `openbank_sanctions_jurisdiction_publication_age_seconds` | age of the newest loaded publication |
| `openbank_sanctions_jurisdiction_verification_age_seconds` | time since the list was compared with its source; over 150 days fires `JurisdictionReferenceDataNotReverified` |

The ages come from dates stored in the table, not from the pod's start, so they are correct on a
freshly started pod and an alert does not clear on a restart. To clear it:

1. Fetch the current publication from the publisher (never from memory or a secondary summary).
2. If it changed, add a migration inserting the new rows with `version + 1` and the new
   `published_on`, and setting `active = false` on the rows it supersedes.
3. If it did not change, add a migration that only moves `verified_on` for that `source_list`.

#### FATF lists: how they were sourced and when they are next due

fatf-gafi.org refuses automated retrieval (a bot check, which is never to be bypassed). V24 was
therefore taken from an **official government republication** of the two statements of
2026-10-30, the Japan Ministry of Finance provisional translations (annex URLs and SHA-256 in the
V24 header), and cross-checked against the US FinCEN release of the same day. This is the one
permitted exception to "never from a secondary summary": an official government copy whose hash
is recorded, checked against a second government source. A grey-list row is `RISK_FACTOR` and
never changes a screen outcome; a call-for-action row is `HIGH_RISK` (review), never `EMBARGO`.

- **Verification-age alert:** `JurisdictionReferenceDataNotReverified` fires for both FATF lists
  on **2027-04-13** (verified 2026-11-14 + 150 days; the EU list, verified 2026-11-11, on
  2027-04-10).
- **Next required update:** after the **FATF plenary of February 2027** — expect the statements in
  the second half of February 2027 (window 2027-02-15 to 2027-03-06; confirm the dates on the
  FATF calendar). Load them within two weeks of publication, and at the latest before
  2027-04-13. The October 2026 statement says FATF will consider countermeasures on Myanmar if
  there is no progress by February 2027 — that is a measure change to review, not a routine
  re-verification.

### Large backlog of POTENTIAL_HIT reviews

1. Check the pending queue: `GET /api/v1/sanctions/pending`
2. Alert the compliance team — pending reviews older than 24 h should be escalated.
3. If the backlog is due to a misconfigured threshold (too many fuzzy matches), adjust the `POTENTIAL_HIT` score threshold in service configuration.

### A check with an incomplete match list

**What it means.** A check with `truncated: true` does not carry every match. That is not a finding
against the person. The status says what to do:

- **`CLEAR`.** This occurs with the `CUSTOMER` profile, when only the reported list of politically
  exposed persons was shortened. The status was decided over all matches and stands. Handle the PEP
  outcome (`pepStatus`) as usual. The steps below do not apply.
- **Any other status.** The check is not a clean result. This service accepts `HIT` or `ESCALATED` as
  its review, not `CLEAR` or `WHITELISTED`. Follow the steps below.

**What the analyst does.**

1. Leave the payment or the customer relationship stopped.
2. Compare the screened name with the identity document or the payment data. If it is incomplete or
   wrong, have it corrected at the source and screen again with the complete name and a new
   idempotency key. The same key returns the stored check. The new check is reviewed on its own.
3. If the name is right and the new check is incomplete too, set the check to `ESCALATED`. The note
   says what was compared.
4. If the evidence shows that the person is the listed one, set `HIT` and follow the procedure for a
   confirmed match.

**Who decides.** The analyst prepares the case. A compliance officer who did not prepare it decides.
With four-eyes enforcement on, as in the sandbox, this service also holds every review until a second
person approves it. The check itself stores one reviewer, so the case names both people.

**On what evidence.** The complete name from the identity document, date and place of birth,
nationality, address and, for a payment, the counterparty's data and the purpose. These are compared
with the source lists themselves, not only with the matches on the check. If the evidence does not
rule out a listed person, the stop remains.

**How it is recorded.** The check keeps its status, reviewer, time and note. The case names the check
id, the lists and their dates, the evidence, both people, the decision and the reason. Personal data
stays in the case and not in the note.

**What follows.** The decision does not change the check: this service has no release for it, and a
later check of the same person is decided again. A payment or customer goes on only where the
calling service has its own recorded release for the case. Otherwise it is rejected, or it stays
stopped.

### False positive rate too high

Symptom: > 10% of screenings result in `POTENTIAL_HIT` but are cleared in review.

1. Check distribution of `overall_score` for POTENTIAL_HIT records:
   ```sql
   SELECT overall_score, count(*) FROM openbank_sanctions.sanctions_checks
   WHERE status = 'POTENTIAL_HIT' GROUP BY overall_score ORDER BY overall_score;
   ```
2. Consider raising the `POTENTIAL_HIT` threshold from 0.85 to 0.90 in the service config.
3. Review frequently-cleared entities for whitelist candidates.

### DB connection pool exhausted

Pool size: 20 (default). If saturated:

1. Check active queries: `SELECT * FROM pg_stat_activity WHERE application_name='sanctions-service'`
2. Kill long-running: `SELECT pg_cancel_backend(pid)`
3. Raise pool: `quarkus.datasource.jdbc.max-size=40` (via config map).

## Tech-stack version matrix

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| Gradle | 9.5.1 |
| PostgreSQL driver | 42.7.x |
| Kafka client | 3.7.x |

## Deploy / release

Per-service CI pipeline (`.github/workflows/ci-sanctions-service.yml`):

1. `./gradlew :openbank-sanctions-service:test` — unit + integration tests
2. `./gradlew :openbank-sanctions-service:quarkusBuild` — fast-jar build
3. CycloneDX SBOM generation
4. Docker image build → push to registry
5. CD: ArgoCD picks up the new tag from the GitOps manifest


## Startup warm-up (#11890)

sanctions sets `openbank.warmup.protected-path: /api/v1/sanctions/pending`, so the libs-runtime warm-up (see openbank-libs docs, 05-operations) exercises this endpoint's security path before the pod reports ready. Measured on this service: first authenticated `GET /api/v1/sanctions/pending` after readiness, median 2622 ms without the warm-up, 967 ms with it; later requests 15–60 ms either way.

## XML feed rejection

OFAC and EU FSF imports now parse through the shared hardened `SecureXml` SAX parser. A feed containing a DOCTYPE is rejected, including external DTDs and entity declarations. On parse failure the import keeps the previously stored list and reports `FAILED_KEPT_EXISTING`; investigate the upstream feed and do not disable the parser guard to force a refresh. `SanctionsImportServiceTest` and `EuFsfSaxParserTest` exercise the rejection.

## Internal mTLS listener in production

In production the service listens on two ports. The plain HTTP port (8123) is unchanged and still serves the probes and every existing caller. Port 8443 is a second listener for east-west callers: TLS 1.3 with a certificate from the platform's private CA, and a client certificate is required. The deployment mounts the certificate, key and CA bundle at `/mnt/internal-tls` from the `sanctions-service-internal-tls` secret; the secret is not optional, so the pod does not start without it.

The client certificate is transport authentication only. The API is authenticated by the OIDC bearer token on both ports, and a request on 8443 with a valid certificate and no token is answered 401, exactly as on the plain port.

`quarkus.http.ssl.client-auth` is fixed when the image is built, under the `%prod` profile in `application.yaml`. The `QUARKUS_HTTP_SSL_CLIENT_AUTH` variable in the deployment only states the same value and cannot change it. Local development and tests run without the listener, so a passing local run does not prove the deployed handshake.

If calls to 8443 fail after a rollout, check together: the mounted secret and its expiry, that the caller presents a certificate from the same CA, the network policy path to 8443, and that the caller still sends a bearer token.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Ongoing monitoring (ADR-0376)

| Property | Default | Purpose |
|---|---|---|
| `openbank.sanctions.monitoring.enabled` (`SANCTIONS_MONITORING_ENABLED`) | `false` | Master switch. Off: registration answers 503 and no run matches anything |
| `openbank.sanctions.monitoring.delta.max-entries-per-run` | `5` | Changed list entries matched per tick |
| `openbank.sanctions.monitoring.delta.max-pending` | `20000` | Backlog above which the delta is replaced by a full re-sweep |
| `openbank.sanctions.monitoring.delta.max-candidates-per-entry` | `5000` | Matches per entry above which the sweep takes over |
| `openbank.sanctions.monitoring.sweep.batch-size` | `25` | Subjects re-evaluated per tick |
| `openbank.sanctions.monitoring.sweep.interval` | `P30D` | How often every subject is fully re-evaluated |
| `openbank.sanctions.monitoring.claim-lease` | `PT15M` | How long a claimed subject or queue row stays claimed |

Metrics (Prometheus names):

| Metric | Reading |
|---|---|
| `openbank_sanctions_monitoring_enabled` | 1 or 0: the flag |
| `openbank_sanctions_monitoring_subjects` | Subjects registered. NaN until a run has observed the registry, so NaN while disabled |
| `openbank_sanctions_monitoring_sweep_incomplete` | Subjects whose last sweep could not read every candidate; not counted as swept, retried after the sweep interval or on a changed registration |
| `openbank_sanctions_monitoring_delta_pending` | Changed entries waiting to be matched |
| `openbank_sanctions_monitoring_sweep_lag_seconds` | How long the least recently swept subject is overdue; 0 while the sweep keeps up |
| `openbank_sanctions_monitoring_findings_total{match_kind,detection}` | Findings written. A match already found, or covered by a clearance, is not counted |
| `openbank_sanctions_monitoring_runs_total{path,outcome}` | Runs by outcome: `completed`, `resweep_requested`, `disabled`, `failed` |

Sizing: the sweep covers `batch-size` subjects per minute, so a full cycle over N subjects takes N / (batch-size × 1440) days; keep that below `sweep.interval` or `sweep_lag_seconds` grows. One delta entry costs a probe of the registry's trigram indexes, not a pass over the registry: measured on one million synthetic subjects, 0.3 s on average (about 0.05 s for an entry with one name, about 0.6 s with five) against 7.3 s for a full scan. The cost grows with the registry and with how common the entry's trigrams are, so 5,000 changed entries a day are about 25 minutes of one database core at that size; the delta is sized for registries up to the low millions and feeds up to the low tens of thousands of changes a day. Above `delta.max-pending` the run requests a re-sweep instead. The figures are from synthetic names on one core; re-measure on real data before raising `delta.max-entries-per-run`.

### Sweep lag growing

`sweep_lag_seconds` above zero means subjects are overdue. Check `runs_total{path="sweep",outcome="failed"}` and the log for `Sanctions monitoring sweep failed for registry row` (a subject that cannot be evaluated is retried after the lease and fails its run each time); otherwise raise `sweep.batch-size`.

### Delta backlog growing

`delta_pending` rising means list changes arrive faster than they are matched. Above `delta.max-pending` the service drops the queue and re-sweeps everyone (`outcome="resweep_requested"`), which is correct and slower. Raising `delta.max-entries-per-run` spends more database time per tick.

### Monitored subjects not fully screened

Alert `SanctionsMonitoringSubjectIncomplete`. The last sweep of these subjects reached the bound of
the candidate search, so ongoing monitoring does not cover them.

1. Find the registry rows in the service log: `sweep incomplete for registry row <id>`.
2. Check the registration with the service that owns the subject: the name as in the
   identity document, no duplicate or placeholder aliases.
3. A changed registration is swept again at once; otherwise the next attempt follows the sweep
   interval. The gauge returns to 0 when every subject was swept in full.
4. If the registration is right and the sweep stays incomplete, hand the subject to compliance.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
