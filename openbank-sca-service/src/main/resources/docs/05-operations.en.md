# Operations

## Build

```
./gradlew :openbank-sca-service:build
./gradlew detekt ktlintCheck koverVerify build   # local gate before a PR
```

Coverage floor (kover): LINE ≥ 40 (money-path baseline; ratchet-only, target 70). Kover excludes `@Path` / `@ApplicationScoped` / `@RegisterForReflection`-annotated classes.

## Image build & deploy

- **fast-jar, host-side build** (CLAUDE.md GitOps rules). The image is assembled by `.github/workflows/Dockerfile.deploy`: it copies `quarkus-app/` into the `openbank-golden-runtime` base (Temurin 25 jlink + CDS on distroless/cc, glibc, #3354; ADR-0410) and runs as non-root user `openbank` (uid 100 / gid 101) with `-XX:+UseZGC`. `openbank-sca-service/Dockerfile` builds nothing (#3016) — the pipeline reads exactly one thing from it, `EXPOSE 8110`.
- Generic build: `openbank-infra/scripts/build-push-service.sh sca-service`.
- **Flyway**: `migrate-at-start: true` with 10 connect-retries. If a checksum mismatch ever occurs on a live DB, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` temporarily, then remove once settled (never rewrite an applied migration).

## Ports

| Port | Purpose |
|---|---|
| 8110 | application HTTP (`/api/v1/sca/**`) |
| 8443 | production HTTPS listener with required client certificate |
| 8085 | management — health, metrics, docs (`root-path /q`) |

The production HTTPS listener requires a trusted client certificate for the TLS connection. For
`/api/*`, the certificate does not authenticate the API caller: the `bearer-only` HTTP permission
requires a valid OIDC bearer token on both HTTPS and HTTP listeners. A certificate with no bearer
must receive HTTP 401 after TLS negotiation; a client with no certificate cannot complete the HTTPS
handshake. Route roles still apply; OPA decisions are enforced only when `AUTHZ_ENFORCE=true`. The
`ScaListenerAuthParityIT` test exercises these cases against both listeners using the production
listener and authentication settings.

## Health probes

- Liveness/readiness via `quarkus-smallrye-health` at `/q/health` (management port 8085): `/q/health/live`, `/q/health/ready`.
- Datasource, Redis, and Kafka health contribute to readiness through the respective Quarkus extensions.

## Serverless tier (ADR-0057)

sca-service is **money-path ⇒ T0** (`rules.yaml: t0_baseline = money_path_services`). T0 means `min > 0` replicas — it is **not** scaled to zero, because a cold start in the payment-authorisation path would add latency to a synchronous money flow. Demoting it below T0 requires an ADR-0030 threat-model update + [approval from one authorized person](../../../../../GOVERNANCE.md).

## Observability

- **Metrics:** Micrometer → Prometheus (`/q/metrics`).
- **Tracing:** OpenTelemetry → OTLP endpoint (`OTEL_EXPORTER_OTLP_ENDPOINT`, default `http://localhost:4317`).
- **Logs:** structured JSON with `traceId` / `spanId` (dev profile switches to plain text).

## Configuration (env)

| Variable | Purpose |
|---|---|
| `POSTGRES_PASSWORD` | DB password (dev placeholder `CHANGE_ME_LOCAL_DEV_ONLY`) |
| `OIDC_CLIENT_SECRET` | Keycloak client secret |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `@Authorize` enforce vs advisory (default `false`) |
| `BUILD_TIME` / `GIT_COMMIT` | BuildInfo for `/api/v1/info` |

`openbank.sca.idempotency-ttl-seconds` (default 300), `openbank.rate-limit.max-concurrent-requests` (100), `openbank.outbox.poll-interval` (5s) are tunable.

## SLO (target)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target |
|---|---|
| Availability | 99.9% (money-path, T0) |
| `POST /challenges` p95 latency | < 300 ms (excludes out-of-band user action) |
| Outbox dispatch lag | < 15 s (5 s poll + retry budget) |
| RTO / RPO | 15 min / 5 min |

## Runbooks

### Outbox not draining
Symptoms: `DEVICE_ENROLLED` events not reaching `openbank.sca.events`; `sca_outbox` rows stuck non-`SENT`.
1. Check Kafka connectivity and the `sca-events-out` channel; the dispatcher circuit breaker may be open (10 req volume, 0.5 failure ratio).
2. Inspect `last_error` on stuck rows. Transient errors are retried (max 2, jitter); persistent failures need the downstream fixed.
3. The dispatcher swallows scheduler errors by design (never crashes the scheduler) — rely on metrics/logs, not pod restarts.

### Push/biometric challenges never complete
Expected when no device decision was posted — **this is correct fail-closed behaviour** (ADR-0021), not a bug. Verify the enrolled device actually called `POST /challenges/{id}/decision` with a valid signature. A signature mismatch returns `401 InvalidDeviceAssertion`; check the device public key and that the signed payload matches `id|decision|amount|currency|creditorIban|reference`.

### Entity-bound device credentials (#10281 item 1)
Since this release `POST /parties/{partyId}/devices` answers `422` for a party that is not a natural person (register type other than `INDIVIDUAL`/`SOLE_TRADER`, or unknown) and `503` when party-service cannot answer. Rows enrolled to a company before that still exist and can still decide challenges raised for that company. Purge them as a reviewed change, never ad hoc:
1. Dry run (read-only): `SCA_DSN=... PARTY_DSN=... python3 openbank-sca-service/scripts/purge_entity_bound_devices.py > inventory.json`. The output carries ids, party type, algorithm and enrolment time only.
2. Attach `inventory.json` to a change record; a second person confirms each row is an entity-bound credential. Tell the affected people they must enrol their device again under their own profile.
3. Apply with the reviewed size: `... --apply --expect-count <N> --archive purged.json`. The script refuses if the inventory changed since review, archives the rows first, and deletes them in one statement.
4. Keep `purged.json` with the change record. Re-run the dry run: it must report `count: 0`.

Signing payload for an `APPROVAL` challenge is its own canonical form: `id|decision|APPROVAL|approvalRequestId|payloadSha256`, plus `|amount|currency|creditorIban` for a payment (amount plain decimal with two fractional digits, currency upper-case, IBAN upper-case without spaces, hash lower-case).

### Redis unavailable
OTP store and idempotency fail. Challenges cannot be created/verified reliably; treat as a hard dependency outage and follow the platform Redis runbook. No durable data is lost (Postgres holds the challenge records and the signed device decisions).

### Flyway checksum mismatch on startup
Set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the gitops env, let the pod start, then remove it. Never edit an applied migration.

### Older image on a newer schema
After an image rollback the database can hold a migration the older image does not know. `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true` in the gitops env lets that image start and keeps the newer row in `flyway_schema_history`. Without it the start fails with a validation error; if `QUARKUS_FLYWAY_REPAIR_AT_START=true` is set as well, repair instead marks that row as deleted and the next newer image runs the migration again. The setting covers only migrations newer than all of the image's own: a changed checksum or a missing older migration still stops the start. The setting does not make the older code fit the newer schema: check that for every migration before rolling back. `OlderImageFlywayHistoryIT` covers the history behaviour.


## Integration tests and the fail-closed service-account flag

OPA treats any principal whose token is not verifiably a person as a service account (`input.principal.service_account`, fail closed). A plain `@TestSecurity` identity carries no JWT, so it counts as a machine and loses human-only grants. Integration tests that act as real staff therefore add `@OidcSecurity` human claims, which is why this module tests with `quarkus-test-security-oidc`.

The OPA integration tests start the sidecar image declared in the SCA deployment and load the repository’s OPA bundle. Gradle fingerprints the selected image and the bundle. A change to the SCA application image alone still selects the module in CI, but it does not invalidate cached test results when an exact trusted cache entry already exists.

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

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
