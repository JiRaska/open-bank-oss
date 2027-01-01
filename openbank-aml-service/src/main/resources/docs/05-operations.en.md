# Operations

## Build & run

```bash
# Build (locally) — fast-jar, never uber-jar
./gradlew :openbank-aml-service:quarkusBuild

# Run dev mode (live reload, OIDC disabled in %dev)
./gradlew :openbank-aml-service:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build

# Container image (single-stage; the recipe is .github/workflows/Dockerfile.deploy)
#   build: host-side, ./gradlew build -Dquarkus.package.jar.type=fast-jar
#   runtime: openbank-golden-runtime (Temurin 25 jlink + CDS on distroless/cc, glibc, #3354; ADR-0410), non-root user (uid 100 / gid 101), -XX:+UseZGC
```

> Build uses the host-side Gradle build, fast-jar packaging (`-Dquarkus.package.jar.type=fast-jar`), per the repo GitOps rules — never in-Docker Gradle, never uber-jar.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/aml/cases/...` | 8117 | business REST API |
| `/api/v1/aml/cases/...` | 8443 | private-CA mTLS listener for in-cluster callers |
| `/api/v1/info` | 8117 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8117 | Swagger UI |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8117 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management interface is on a **separate port 8085** (`quarkus.management.enabled=true`, root-path `/q`). It is disabled under `%test`.

In production, port 8443 requires a client certificate trusted by the private CA. Its server certificate and trust bundle are mounted from the `aml-service-internal-tls` Certificate; the service uses TLS 1.3. The listener is deployed before callers move to it. Port 8117 stays available for the existing readiness and admin UI paths during that transition. Verify that the Certificate is Ready and that 8443 accepts an authorized client before switching callers; if the listener fails, leave callers on 8117 and restore the previous deployment.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — Vault in prod |
| (datasource) | `postgresql://localhost:5432/openbank_aml` | reactive + JDBC URL |
| (kafka) | `localhost:29092` | Kafka bootstrap servers |
| (redis) | `redis://localhost:6379` | idempotency cache |
| (oidc) | `http://localhost:8080/realms/openbank` | OIDC issuer, client `openbank-services` |
| `OPA_URL` | `http://localhost:8181` | OPA sidecar PDP (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | flip OPA from advisory to enforce |
| `openbank.aml.auto-clear` | `false` | **sandbox-only** auto-clear of onboarding cases — keep `false` in prod |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata surfaced in `/api/v1/info` |

Logging is JSON to console (`quarkus.log.console.json=true`), human-readable under `%dev`.

## Resilience

Configured under `openbank.resilience` and on the Kafka publisher:
- **Rate limit:** `max-concurrent-requests=100`.
- **Circuit breaker:** requestVolumeThreshold 10, failureRatio 0.5, successThreshold 5, delay 10s.
- **Retry:** maxRetries 2, delay 300ms, jitter 150ms. **Timeout:** 15s (request), 3s (Kafka publish).
- **Publisher:** `@Bulkhead(1,1)`, `@CircuitBreaker`, `@Retry`, `@Timeout(3000)`.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — datasource + Kafka + Redis reachable.

Flyway runs at start (`migrate-at-start=true`, 10 connect retries × 2s) so a cold DB does not crash the pod immediately.

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="aml-service"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST (create case) | < 300 ms | DB write + outbox insert |
| Outbox lag | < 10 s | oldest PENDING `aml_outbox` row age (dispatcher runs every 5s) |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Serverless tier (ADR-0057)

`aml-service` has **no explicit declared tier** in `rules.yaml: finops.tiering.declared` and is not a money-path service, so it inherits the classifier-driven default (unclassified until measured). The outbox dispatcher is `@Scheduled` and the Deployment must run **`replicas: 1`** as the single outbox writer — so scale-to-zero is constrained by the dispatcher: any tiering must keep exactly one writer warm (the cold-start / single-writer guardrails in ADR-0057 apply).

## Runbooks

### Outbox lag growing

1. Count PENDING: `SELECT count(*) FROM aml_outbox WHERE status='PENDING';`
2. Check Kafka reachability: `kcat -L -b kafka:9092`.
3. Check dispatcher logs: `kubectl logs -l app=aml-service | grep AmlOutboxDispatcher`.
4. Confirm exactly one replica (single writer). If a row is stuck FAILED with retries exhausted it moves to DEAD — inspect `last_error`.

### Decision rejected with 409

Symptom: `409 conflict` (`InvalidAmlCaseStateTransitionException`). Cause: the requested `targetStatus` is not a legal transition from the current status, or the case is already terminal (`CLEARED`/`BLOCKED`). Action: re-fetch the case, choose a valid transition; terminal cases cannot be reopened.

### Onboarding cases not clearing in sandbox

Check `openbank.aml.auto-clear` — it is `false` by default. In production this is intentional (analyst decision required). In sandbox, set it `true` to let `PartyEventConsumer` auto-clear onboarding cases.

### Flyway checksum mismatch on startup

Never edit an applied migration. If a checksum mismatch blocks startup, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the GitOps env, let the DB settle, then remove it.

## Deploy / release

- Per-service CI pipeline (path-scoped): test → fast-jar build → SBOM → image build/push → ArgoCD picks up the tag.
- **Version bump:** any change under `src/main/**` bumps `version.txt` per commit type — but release-please owns the release axis; do not hand-bump `version.txt` against an open Release PR.
- For image-tag merge conflicts in GitOps take `--ours` (the freshly built tag), never blind `--theirs`.

## Tests

- Unit: `AmlCaseServiceTest`, `AmlCaseTest` (state machine), `AmlOutboxDispatchTest`.
- Integration: `AmlOutboxDispatchIT` with `PostgresRedisTestResource` (Testcontainers — isolated Postgres + Valkey per test JVM, CI infra sweep #578). Under `%test` the scheduler is disabled so the IT drives `dispatchScheduledBatch()` explicitly.
- Coverage is ratchet-only (Kover, ADR-0020) — never lower it.

## Internal mTLS listener

In production the AML service requires a client certificate on its TLS listener at port 8443. The existing HTTP listener at port 8117 remains enabled for readiness and Admin UI discovery; it is a separate path from caller mTLS. During rollout, verify that callers present certificates from the trusted private CA to 8443 and that readiness still probes 8117. A ready pod or a successful HTTP probe does not establish that the client-authenticated listener works. The client-auth requirement is build-time Quarkus configuration, so it belongs to the production profile rather than a deployment environment override.

The generated ingress policy now grants migrated caller namespaces only port 8443. Admin UI and the security scanner retain port 8117; traffic within the AML namespace remains allowed. A caller that still needs HTTP must be identified before tightening its namespace rule.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Transaction-monitoring intake (ADR-0371)

- Channels `ledger-events-in` (`openbank.ledger.journal.posted`) and `transaction-events-in` (`openbank.transactions.transaction.initiated`), consumer group `openbank-aml-service`. Each rethrows what it cannot record; the connector parks the record on `openbank.dlq.aml.<channel>`.
- `openbank.aml.monitoring.attribution.*`: `enabled`, `interval`, `initial-delay`, `batch-limit`, `origin-grace`.
- Metrics: `openbank_aml_monitoring_booked_movements_total{outcome}`, `openbank_aml_monitoring_transaction_origins_total{outcome}`, `openbank_aml_monitoring_movements_uncounted`, `openbank_aml_monitoring_movements_oldest_uncounted_age_seconds`, and the workflow-liveness gauges for `aml-movement-attribution`.
- A growing `movements_uncounted` with a live sweep means accounts are not resolving to a party: check the account authority, then the rows with `last_attempt_at` set and `counted_at` null.

## Transaction-monitoring evaluation (ADR-0371)

- `openbank.aml.monitoring.evaluation.*`: `enabled`, `cron`, `page-size`, `open-cases` (default `false` = SHADOW).
- Metrics: `openbank_aml_monitoring_evaluations_total{outcome}`, `openbank_aml_monitoring_hits_total{scenario}`, `openbank_aml_monitoring_cases_opened_total{scenario}`, `openbank_aml_monitoring_cases_oldest_undecided_age_seconds`, and the workflow-liveness gauges for `aml-monitoring-evaluation`.
- Liveness is recorded only by a tick that reached every active party. A stale gauge while movements are being counted means evaluation is not running.

## Held-payment case intake (ADR-0374)

- Channel `payment-held-in` (env `AML_PAYMENT_HELD_CONSUMER_ENABLED`, off by default) reads the event topic of each payment rail that has adopted the admission chain, today `openbank.domestic.payment.events`, `openbank.payments.swift.event` and `openbank.sepa.payment.events`, and opens one case per held payment from the rail's `PAYMENT_HELD` event. The rail is bound to the topic, so an event that names another rail is dead-lettered. Every other event type on the topics is ignored. Switching the channel on starts the intake for all of these rails. Switch it on in its own manifest change, in this order: every pod of this service runs the version with V21; domestic-payment with the creator in `PAYMENT_HELD` is live and verified; the three event topics, `openbank.dlq.aml.payment-held-in` and the Read and Write grants of the service's KafkaUser are verified in the cluster; then the switch. The channel starts from the earliest record, so check first which `PAYMENT_HELD` events the topics already hold: each one gets a case. Only after that switch on the admission chain of domestic-payment or deploy swift-service with screening holds. The creation event of such a case carries `origin: PAYMENT_HOLD_INTAKE`, which tells the rail that its hold has a case; the SWIFT rail repeats its event until it sees that.
- The case: screening type `TRANSACTION_MONITORING`, risk `HIGH` (so it opens `UNDER_REVIEW`), alert code `PAYMENT_HELD`, idempotency key `payment-hold:<rail>:<paymentId>`, `transactionId` = the payment. The alert detail lists why the payment is held, when the hold expires (an MT103 hold never does) and what each control answered, up to 16 000 characters with a visible mark where it was cut. A rail that finds a new hold reason at release asks for another review of the same payment (`review` 2, 3, … on the event); each review opens its own case, under the same key with `:<review>` appended, and a decision covers only the reasons its own case lists.
- Deciding the case ends the hold on the rail: `CLEARED` releases the payment, `BLOCKED` rejects it. `ESCALATED` and `UNDER_REVIEW` leave it waiting, and it is then rejected when the hold expires, if it does.
- A case can be cleared only when its event names who created the payment (`initiatedBy`, `initiatorPersonId`). A case without a known creator can be blocked, and the payment is then submitted again. V21 fills in nothing for existing cases. Deployment order: check for open hold cases immediately before the version with V21 is deployed, and decide them first. A payment service that names the creator is live and verified before the intake is switched on.
- Opening the case depends only on this service's own database. A rail that could not read the debtor's standing sends no party; the intake does not ask the account authority, it opens the case with the party unset (`party_id IS NULL`). Both case events then publish `partyId: null`; the REST response, whose `partyId` is required, says `partyResolved: false` beside the all-zero UUID, which identifies nobody. The intake never files the account id as the party. Nothing else stores a missing party: every other case publishes and answers its stored `party_id` unchanged, including a case where a rail filed the account id there.
- The party-resolution sweep fills the party in from the case's account once the account authority answers. A lookup that does not succeed (authority unreachable, an error answer, an account it does not know) stamps `party_resolution_attempted_at`, and each tick takes the least recently attempted cases first, so a case that cannot be resolved does not hold up the ones behind it. `openbank_aml_cases_party_unresolved` is the backlog; `GET /api/v1/aml/cases?partyResolved=false` lists it. A case can be decided while its party is unresolved.
- A decision on a case with no established party is published as usual, because the rail needs it and reads the case key, not the party. That event carries `partyId: null`, so it holds nothing for a consumer that acts per party: party-service has no party to apply it to, context-service has none to record it under. A `BLOCKED` is not lost to the party. In the transaction that resolves the party of a case that was stored with none, a `BLOCKED` is published once more on `aml.case.status_changed.v1` with the real party: `previousStatus` and `newStatus` are both `BLOCKED`, and it carries no case key, alert code or payment id, so a rail does not take it for a second decision. Nothing else is ever published again: party-service keeps one AML status per party and the last event wins, so a repeated `CLEARED` could re-activate a party another case blocked, while a repeated `BLOCKED` can only block. A party blocked this way stays blocked until someone clears it the usual way. Resolving a case that carried the account id as its party publishes nothing, as before. A decision and a resolution of the same case are serialised on the case row: a decision that was read before the resolution and written after it is refused with 409 and succeeds when retried.
- Until that event is consumed, a `BLOCKED` on a case with no party has blocked the payment but not the party. `openbank_aml_cases_party_unresolved` staying above zero is therefore also a count of decisions that may not have reached a party yet; a case whose account the authority does not know never gets one.
- Erasure (`PARTY_ERASED`) follows one rule for every case of the party: `customer_reference` becomes `ERASED-<partyId>`, `matched_entity` and `alert_detail` are cleared, the row stays. A case that does not name the party yet cannot be found by the erasure, so the erasure is recorded (`aml_erased_party`: party id and time) and a case the sweep attaches to that party later is anonymised in the same transaction that attaches it. Until then, and for a case that never resolves, the data stays on a case that names no party.
- Until a case is resolved it is outside the `?partyId=` list filter and a suspicious-transaction report for that party.
- Only an event that cannot be read (including one that names no debtor account, or a case key other than its own), a hold whose key is held by a case the intake did not open, and a failed write to the case store go to `openbank.dlq.aml.payment-held-in`. A record there is a payment held with no case: replay it or decide the payment on the rail before its hold expires.
- The key namespace `payment-hold:` is reserved: `POST /api/v1/aml/cases` refuses it (and `tm:`) with 400, so no case but the intake's own can be created under a hold key. Every case also records which entry point opened it (`origin`, set by the service and never by a caller). A case of another origin under a hold key can therefore only come from a build that predates the reservation, and two things hold for it. It cannot be decided: `PUT /decision` answers 409, so no decision event can leave under a hold key from a case the intake did not open, and no rail releases a payment on it. And the intake does not take it for the hold's case: the hold event is dead-lettered, `openbank_aml_payment_held_foreign_key_claims_total` is incremented and an ERROR line names the case. The payment then stays held and is rejected when the hold expires, unless it is decided on the rail.
- Any increment of `openbank_aml_payment_held_foreign_key_claims_total` deserves a look at who created that case and whether it was decided before this build ran: a decision published earlier under the hold key cannot be recalled from here, and whether the rail acted on it is the rail's record to check.
- Metric: `openbank_aml_payment_held_events_total{outcome}` with `case_opened`, `ignored` (another event type) and `rejected`.
- Before turning the channel on: every running aml-service pod must be on a build that can read a case without a party, and every consumer of `openbank.aml.events` must be on a build that accepts `partyId: null`. With the channel off, no case is stored without a party and nothing on the topic differs from before.
- Switch it on together with the rail's chain, never the rail alone: a hold whose case is never opened ends by expiry, in rejection.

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

## Trace sampling

Head sampling is `parentbased_traceidratio` with the ratio read from
`OTEL_TRACES_SAMPLER_ARG` (set to 0.1 in the gitops env; 0.1 when unset), so about one
new root trace in ten is exported; a request that arrives with a sampled `traceparent`
stays sampled (#17923, ADR-0077). Alerts and SLOs read the Micrometer HTTP metrics,
which count every request regardless of sampling. Tests always record every span:
`openbank-libs-testing` pins `always_on` for the `test` profile.
