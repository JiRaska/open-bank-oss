# Operations

## Build & run

```bash
# Build (locally)
./gradlew :openbank-account-service:quarkusBuild

# Run dev mode (live reload)
./gradlew :openbank-account-service:quarkusDev

# Docker (from openbank-infra/)
docker compose build account-service
docker compose up -d account-service
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/accounts/...` | 8100 | business REST API |
| `/api/v1/authorizations/...` | 8100 | authorization management |
| `/api/v1/info` | 8100 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8100 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8100 | OpenAPI spec |
| `/q/swagger-ui` | 8100 | Swagger UI (dev only) |
| `/q/health` | 8100 | liveness + readiness |
| `/q/metrics` | 8100 | Prometheus |

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_HOST` | `localhost` | DB host (in docker: `openbank-postgres`) |
| `POSTGRES_PASSWORD` | `openbank_pgpass_local_dev` | DB password — **MUST be overridden in prod via Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `REDIS_URL` | `redis://localhost:6379` | Idempotency cache |
| `KEYCLOAK_URL` | `http://localhost:8080` | OIDC issuer |
| `QUARKUS_LOG_LEVEL` | `INFO` | per-package: `com.openbank.account=DEBUG` |

⬜ **This does not happen.** There is no `BootstrapVerifier` in `openbank-libs` (`git grep BootstrapVerifier -- '*.kt'` returns 0) — ADR-0017 prescribes one and its own delivery note records that it was never shipped. Startup is therefore not aborted on a dev placeholder in the prod profile, because nothing checks for one.

What actually holds the property: the deployed manifest `openbank-infra/gitops/components/accounts/account-service.yaml` takes credentials through `secretKeyRef` from ESO/OpenBao (ADR-0007) and carries no `CHANGE_ME` or `_local_dev_only` literal. That is a configuration property, not a boot-time control — a deployment with a bad value is not refused, it simply fails to reach the database (#8426).

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — DB connection pool + Kafka producer + Redis.

Probe settings in `k8s/account-service.yaml`:

```yaml
livenessProbe:
  httpGet: { path: /q/health/live, port: 8100 }
  initialDelaySeconds: 30
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /q/health/ready, port: 8100 }
  initialDelaySeconds: 10
  periodSeconds: 5
```

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% (8.76 h/year downtime) | Prometheus `up{service="account-service"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST (open account) | < 300 ms | includes DB write + outbox insert |
| Outbox lag | < 2 s | `account_outbox_pending_age_seconds` (custom metric) |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag growing

1. Check `account_outbox` PENDING count: `SELECT count(*) FROM account.account_outbox WHERE status='PENDING'`
2. Check Kafka broker reachability: `kcat -L -b kafka:9092`
3. Check dispatcher logs: `kubectl logs -l app=account-service | grep AccountOutboxDispatcher`
4. If > 10k PENDING: raise batch size (`OUTBOX_BATCH_SIZE=500`) and dispatcher thread count.

### Idempotency key conflict

Symptom: 409 `idempotency-key-mismatch`. Cause: the client reused the key with a different payload. Action: do NOT retry — fix the client, or use a new key.

### DB connection pool exhausted

Pool size: 30 (default). If saturated:

1. Check active queries: `SELECT * FROM pg_stat_activity WHERE datname='openbank' AND application_name='account-service'`
2. Long-running TX? Kill: `SELECT pg_cancel_backend(pid)`
3. Raise pool: `quarkus.datasource.reactive.max-size=50` (via config map).

### Account opening refused: PRODUCT_CATALOG_UNAVAILABLE / PRODUCT_REVISION_NOT_PUBLISHED

Since ADR-0341 D1 an account opens only with a pinned PUBLISHED catalog revision (fail-closed on the
pin; nothing is persisted on a refusal). Outcomes are counted by
`openbank_account_product_revision_pin_total{outcome}` (`pinned`, `catalog_unavailable`,
`no_published_revision`, `product_not_found`, `product_not_eligible`).

- `catalog_unavailable` rising: product-catalog is down, scaled to zero, or refusing the service
  token (a 401/403 is counted here too, never as "not found"). Catalog reads use the shared `read`
  resilience profile (2 s timeout, 2 retries, circuit breaker); check the catalog's pods and the
  `product-catalog-api` rest-client URL / Host override. Onboarding openings from Kafka retry and then
  dead-letter, so they replay once the catalog is back.
- `no_published_revision`: the product has no revision published at the opening instant. A catalog
  owner publishes one; the service cannot work around it.
- `openbank_account_product_revision_unpinned` is the backfill debt (accounts opened before V33); it
  must not grow. A rise means an opening path skipped the pin. See 04-data, backfill plan.

### Which standing do account reads return?

`openbank_account_standing_answers_total{account_status, may_debit, may_credit}` counts each answered read
of one account (`GET /api/v1/accounts/{accountId}` and `GET /api/v1/accounts/iban/{iban}`) by the standing it
returned. `may_debit` and `may_credit` are `true`, `false` or `unavailable`; `unavailable` means that standing
could not be established and is never counted as `false`. Lists, refused reads and unknown accounts are not
counted. The labels carry no identifier. If counting fails, the read is still answered.

- Before a service starts to depend on standing, `increase(...{account_status="active", may_debit="true",
  may_credit="true"}[1h])` above zero shows that ordinary reads return a usable answer
  to some caller. It does not show that the new service's own identity may read accounts; check that separately.
- `unavailable` rising: check `openbank_account_restriction_source_failure_active` first.

### Product-IR onOpen shadow (ADR-0352 §9)

The legacy opening path decides; the shadow only compares. `ProductShadowScheduler` (every 5 m,
`openbank.account.product-shadow.*`) enqueues committed, pinned accounts into
`account_product_shadow_input` (V43) and re-decides each with the `onOpen` hook of the revision the
account was pinned to, after the publish-path signature has been verified
(`openbank.account.product-shadow.verification.mode`: `disabled` default, `openbao`, `hmac` dev/test
only). It never runs inside an opening, so it cannot block, delay or fail one. A refused opening writes
no row, so only allowed openings are compared. `openbank.account.product-ir.decision-mode` is `shadow` by
default; an unknown value fails the boot.

ADR-0403 D5 (#18533): `openbank.account.product-shadow.verification.accepted-key-ids` lists every classical key id a revision may be signed under (absent: `key-id` only); a signature under any other id fails verification. `dual-required-key-ids` names the key marker (the dual format's fresh `product-ir-publish-v2`): a revision signed under it must carry an ML-DSA-87 half that verifies locally under a key from `ml-dsa-trusted-keys` (`keyId:base64`, the public key of OpenBao Transit key `product-ir-publish-ml-dsa`), otherwise it is `verification_failed`. The only ids that may verify without the half are the ones in `legacy-key-ids` (default `product-ir-publish`); never list the v2 key there. The service refuses to boot, in every mode, when an accepted id (`key-id` included) is neither dual-required nor legacy, when an id is both, when a dual-required id has no trusted key, or when trusted keys are configured and no id is dual-required. Once a dual revision of a product is stored locally, a later revision of it without the half is refused, also after a restart. The half is kept with the local copy (columns `ml_dsa_key_id`, `ml_dsa_signature`). Configure all three in every consumer before product-catalog switches to the `dual` format.

**Do not return product-catalog from `dual` to `classical`.** Every later revision of a product that already has a dual one is then signed without a half and is refused here, permanently and by design. Roll a bad dual revision forward with another dual one. Dropping the V46 columns on a rollback is just as final: the local copy is immutable and is read before the catalog, so a dual-required revision without its stored half is refused and never fetched again (the rollback note inside V46 says "until re-fetched", which is wrong; an applied migration is not edited).

`decision-mode: ir` (built, off everywhere): the verified `onOpen` hook decides an opening before anything
is written (before the passport intent too), on the pin instant, and refuses where it cannot decide; the
legacy path never decides instead. The boot fails for `ir` with `verification.mode=disabled` or with a
verifier that cannot be built (missing secret, unreadable CA file). Refusals answer 503 `PRODUCT_IR_UNAVAILABLE` + `Retry-After` (reasons
`REVISION_UNAVAILABLE`, `VERIFIER_UNAVAILABLE`, `RESOLUTION_FAILED`) or 422 `PRODUCT_IR_UNDECIDABLE`;
the reason is in the log and in `refused_total{reason}` and a rejecting rule
answers 422 `PRODUCT_IR_REJECTED`. Series (registered at 0 in every mode):
`openbank_product_ir_opening_decision_total{outcome=ALLOWED|NO_ONOPEN_RULES|REJECTED|REFUSED}` and
`openbank_product_ir_opening_refused_total{reason}`. Before setting `ir` in an environment: shadow
divergence zero there and `openbao` verification working. Rollback: set `ACCOUNT_PRODUCT_IR_DECISION_MODE=shadow`.

Series (`consumer="account"`): `openbank_product_shadow_inputs_total`,
`openbank_product_shadow_compared_total{product,rule_id}`, `openbank_product_shadow_diverged_total{product,rule_id}`,
`openbank_product_shadow_not_comparable_total{reason}`; liveness workflow `account-product-shadow`.

- `diverged_total` above zero: the IR would refuse an opening the legacy path allowed. Read the queue
  row (`outcome = 'DIVERGED'`, `rule_id`) and the revision; do not switch.
- `not_comparable{reason="verification_disabled"}`: verification is off, so nothing is compared. This is
  never agreement.
- `not_comparable{reason="rule_unmapped"}`: an `onOpen` rule is gated on customer attributes the opening
  state does not carry; it is counted, not compared.
- Workflow stale: the scheduler stopped succeeding; check pod logs for `product shadow`.
- `openbank_product_shadow_completed_total{outcome}` counts every finished queue row once (inputs reconcile
  with it); `openbank_product_shadow_persist_failed_total` counts queue rows that could not be written (the
  lease reclaims them with one more attempt). Completed rows are purged after `retention-days` (90).
- Alert `ProductShadowEvidenceLost`: a row ended `_EXHAUSTED` after 12 attempts, so that opening has no verdict.
  Alert `ProductShadowOutcomeNotWritten`: a row could not be written or its claim was lost, and the process
  still runs 15 minutes later. `ProductShadowStalled` can also mean that every attempt fails as
  `TRANSIENT_FAILURE`, not only that the scheduler is dead.
- Reopening: a row that ended `_EXHAUSTED` can be compared again as long as the row exists (`retention-days`
  after it finished, 90 by default). It holds no facts of its own; the comparator reads the account and its pin
  again, and an account that is gone ends as `SOURCE_MISSING`. Intake does not queue the opening again while
  its row exists. There is no endpoint for this. It is a reviewed database change, made after the cause is
  fixed and while no worker is processing the queue: in `account_product_shadow_input` set
  `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` and clear `claimed_at`, `claim_token`,
  `completed_at` and `outcome`, only on rows whose outcome ends in `_EXHAUSTED`.
- `openbank_product_shadow_verifier_config_failed_total` above zero: verification is misconfigured (unknown
  mode, `hmac` in production, missing secret, unreadable CA file). The service still boots and openings are
  unaffected, but the shadow compares nothing until the configuration is fixed.
- Prerequisites for `verification.mode=openbao` (not provided by this service): an OpenBao role for account
  with `verify` only on the publish key, `verification.openbao.ca-file` pointing at OpenBao's CA, and an
  egress NetworkPolicy to OpenBao.

## Tech-stack version matrix

Auto-generated from `libs.versions.toml` at build, available in the `/api/v1/info` payload:

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| Gradle | 9.5.1 |
| PostgreSQL driver | 42.7.x |
| Kafka client | 3.7.x |
| Jackson | 2.18.x |

## Local dev

```bash
# Start infra (postgres, kafka, redis, keycloak)
make up

# Run service in dev mode
./gradlew :openbank-account-service:quarkusDev

# Test endpoint
curl -H "Authorization: Bearer $(./scripts/get-token.sh)" \
     http://localhost:8100/api/v1/accounts

# Live edit code → automatic restart, no rebuild needed
```

## Deploy / release

Per-service CI pipeline (`.github/workflows/ci-account-service.yml`):

1. `./gradlew :openbank-account-service:test` — unit + integration tests
2. `./gradlew :openbank-account-service:quarkusBuild` — fast-jar build
3. CycloneDX SBOM generation
4. Docker image build → push to registry
5. CD: ArgoCD picks up the new tag from `k8s/account-service.yaml` bump

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Calls to transaction-service

The welcome-bonus credit is sent through the shared `TransactionClient` facade of the generated `openbank-client-transaction` module (ADR-0319), which classifies the HTTP answer in one place. A 2xx counts as granted only when the facade reads a COMPLETED transaction and the adapter sees its transaction id; any other 2xx state (FAILED, in progress, unreadable) is thrown as a completion-uncertain error and retried under the same idempotency key. A 409 or a 400/422 refusal still fails the grant, as the client's own exception did before. Any other status, or a dropped connection, is thrown so the caller retries; the request must retain the original idempotency key `welcome-bonus-<accountId>`. This source does not establish live provider protection for every concurrent or cross-date replay. No configuration changed.

A missing transaction id remains uncertain and never grants the welcome bonus. This preserves the former acknowledgement binding requirement. The accepted 200/201/202/206 statuses are unchanged by this repair. Existing exception logging outside this check is not claimed to be anonymous.


### Published catalog read identity

Account product and published-revision reads use the account-owned named `m2m` client.
The issuer must reconcile its `catalog:read` scope before rollout; no operator role is needed.
Authorization refusal remains a fail-closed catalog-unavailable result. Verify the normal
account identity against the published-revision read before activation; a source change or
mock token does not prove live issuer configuration. Rollback the read grant, scope and client
selection together, preserving all recorded account pins.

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

### Sandbox fixture without a welcome bonus

Set `OPENBANK_WELCOME_BONUS_EXCLUDED_PARTY_ID` to the dedicated fixture party UUID and verify
the Account rollout before creating or activating that party. The operator Party API supports a
caller-supplied UUID. The exclusion leaves CURRENT and SAVINGS activation intact and suppresses
both the credit and its notification for that UUID. Leave it unset where no exclusion is needed.

Account balance reads accept an optional ISO 4217 currency. An explicit currency selects the matching active pocket, while omission retains the primary-currency behavior. A missing pocket or balance returns 404. Deploy this additive read before Domestic begins requesting the held payment currency.

## Test JVM heap

Account tests that declare `@TestProfile` run in `accountProfileTest`, one class per JVM and two JVMs at a time. The task selects each annotated class, including a profile class declared in another test file. The rest of the suite stays in the shared 3g worker. A `@TestProfile` boot leaves its classloader retained, and raising the heap again does not bound that growth. Forking every test class released the heap and overran the 45-minute service CI timeout, so only the profile classes leave the shared worker (#18722).


## Independent review of a pending request

**Scope.** `account.freeze`.

Confirm the exact account and the reason for the freeze. This queue is separate from the account lifecycle proposal form.

Use `/api/v1/accounts/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `account.approval.read` and
PATCH with `account.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.accountDisposition` prepares the vote. Its staff session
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
