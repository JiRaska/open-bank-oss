# Operations

## Build & run

```bash
# Build (locally, host-side fast-jar — never uber-jar)
./gradlew :openbank-ledger-service:quarkusBuild

# Run dev mode (live reload; OIDC + scheduler behaviour adjusted via %dev)
./gradlew :openbank-ledger-service:quarkusDev

# Local gate before a PR
./gradlew :openbank-ledger-service:detekt ktlintCheck koverVerify build

# Image build/push (host-side build first)
openbank-infra/scripts/build-push-service.sh ledger-service
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

The build uses the `openbank.quarkus-service` convention plugin (ADR-0049 D1). Kover floor is enforced at **40%** lines (`koverVerify` wired into `check`); money-path target is 70%. Provider-side Pact verification runs against the shared `pacts/` dir (ADR-0063).

To replay the two exact Transaction journal interactions, run
`:openbank-ledger-service:transactionSyntheticProviderPactTest` with
`-Dtransaction.synthetic.pact.file=/absolute/path/to/pact.json` and
`-Dtransaction.synthetic.pact.sha256=<sha256>`. Run once per approved worker Pact snapshot.
The test uses disposable PostgreSQL, Redpanda and Valkey. It verifies both journal routes
and their stored synthetic classification, and checks that an unauthenticated synthetic request
is rejected. The scoped Transaction identity applies only to the fixture. The task does not
publish verification results to Pact Broker.

At runtime, `openbank-transaction` has a method-scoped synthetic taint relay on
`POST /api/v1/journals/synthetic` and `POST /api/v1/journals/booked`; the ordinary journal route
does not relay it for this client. Other narrowly scoped relays may exist for other callers.
The synthetic route retains `ROLE_API` or `ROLE_OPERATOR` and `ledger.create`; the booked route
retains `ROLE_API`, `ledger.create`, and its Transaction workload identity check.
This relay is off by default. Enabling `OPENBANK_SYNTHETIC_TRANSFER_RELAY_ENABLED` also requires
the exact `OPENBANK_SYNTHETIC_TRANSFER_SOURCE_ACCOUNT_ID` and
`OPENBANK_SYNTHETIC_TRANSFER_TARGET_ACCOUNT_ID` pair. A relayed synthetic journal is accepted only
with those two accounts, one debit and one credit, and 0.01 CZK in both native and base amounts.
Ordinary booked journals (`synthetic: false`, no taint header) are unaffected.

The standard Gradle `test` task caps its JVM heap at 3 GiB, with a 2 GiB cap for specialized test tasks.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/journals/...` | 8101 | business REST API (ledger) |
| `/api/v1/ledger/fx-revaluation` | 8101 | FX revaluation ops trigger |
| `/api/v1/info` | 8101 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/swagger-ui` | 8085 | Swagger UI (dev only) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management endpoints live on the dedicated **management port 8085** (`quarkus.management.root-path: /q`); the business API is on **8101**.

### API authentication on the production listeners

The production HTTPS listener requires a trusted client certificate for the TLS connection. For every `/api/*` request, both that listener and the plain HTTP listener require an OIDC bearer token: a certificate alone cannot establish the API principal. A certificate-only request must receive 401, while a valid bearer token proceeds to the existing role and authorization checks. The listener parity integration test exercises both paths with production listener settings.

This listener rule does not itself enable OPA enforcement. `AUTHZ_ENFORCE` defaults to `false` in `application.yaml`; the deployment must explicitly set it to `true` for OPA decisions to block requests. The four-eyes enforcement switch is independent and also defaults to `false`.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `QUARKUS_DATASOURCE_REACTIVE_URL` / `..._JDBC_URL` | `…localhost:5432/openbank_ledger` | reactive (app) + JDBC (Flyway) datasource |
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | (cluster) | Kafka brokers for the outbox topic |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `FX_SERVICE_URL` | `http://localhost:8119` | fx-service REST base (ČNB rates) |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata for `/api/v1/info` |
| `openbank.ledger.partition.*` | see below | partition lifecycle knobs |
| `OPENBANK_LEDGER_FACTORING_BINDINGS` | unset (factoring journals answered with 503) | `SIDE:account` pairs factoring may post, comma-separated |

Partition knobs (`application.yaml`): `future-years: 2`, `retention-years: 10`, `drop-enabled: false`, `dry-run: true`. Flipping `drop-enabled`/`dry-run` is a deliberate, archived operator action — DROP is physically destructive.

Security response headers (CSP, HSTS, X-Frame-Options DENY, nosniff, etc.) are set in `application.yaml`. Rate limiting: `openbank.rate-limit` (max 100 concurrent requests).

## Serverless tier (ADR-0057)

ledger-service is a **money-path / T0** service. T0 is the highest-availability tier and is **not** scaled to zero — it is always-on with `replicas: 1` (single-writer outbox invariant, ADR-0050 N4). The scale-to-zero classifier explicitly excludes money-path services; T0 demotion would require an ADR-0030 threat model + 2 approvals.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — reactive PG connection + Kafka producer.

Flyway is configured with `connect-retries: 10` / `2s` interval so the pod tolerates a slow DB at startup.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.95% (money-path / T0) | `up{service="ledger-service"}` |
| Latency p95 GET (journals/trial-balance) | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST (post journal) | < 300 ms | includes balance validation + outbox insert |
| Outbox lag | < 10 s (dispatch tick = 5 s) | pending-age of `ledger_outbox` |
| Trial balance | nets to zero, always | `GET /journals/trial-balance` `balanced=true` |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag growing

1. Count PENDING: `SELECT count(*) FROM ledger_outbox WHERE status='PENDING'`.
2. Check Kafka reachability and the dispatcher tick logs: `kubectl logs -l app=ledger-service | grep LedgerOutboxDispatcher`.
3. Single-writer invariant: ledger Deployment **must** stay `replicas: 1`. Do NOT scale out to clear a backlog — that breaks the in-JVM `SKIP` single-claim guarantee (`FOR UPDATE SKIP LOCKED` is the tracked multi-writer refinement).
4. Repeated per-row failures move a row toward DEAD (bounded, ADR-0050 N5); inspect `last_error` / `attempt_count`.

### Trial balance does not net to zero

Treat as a P1 accounting-integrity incident. Per-currency balancing (ADR-0025) is enforced at post time, so a non-zero trial balance points to data corruption or a partition-routing miss. Freeze postings, snapshot the journal, and reconcile against `balance-service` before any correcting entry. Corrections are reversal-only — never edit a posted entry.

The synthetic-dimension HTTP integration test now supplies an OIDC `azp`, subject and service-account username for its trusted canary instead of relying on a test role alone. It checks the journal row's synthetic flag and the default, real-only, synthetic-only and all-population trial balances. This is a local test identity and does not establish that the deployed identity provider has issued the same claims or that live trial-balance filtering has been exercised.

### FX revaluation missed / re-run

The daily run is automated by `FxRevaluationScheduler`. To re-run for a business day: `POST /api/v1/ledger/fx-revaluation?date=YYYY-MM-DD` (operator). It is idempotent (`fx-reval-{date}`) — one entry per day, same-day re-run is a no-op. A missing ČNB rate for a currency skips only that leg (logged WARN).

### A scheduled job failed

FX revaluation, partition maintenance and the tie-out freshness check run under the cluster lock. A failed run is rolled back and logged, and workflow liveness is recorded only after the commit.

- **FX revaluation:** the next daily run marks the open position at its own day's fixing. It does not post an entry for the failed day. Re-run the failed day as described above, but only before the next daily run (15:00 Europe/Prague by default). After that run do not backfill it: the open position is already marked at the newer fixing, and an entry dated to the earlier day would misstate the later one.
- **Partition maintenance:** the next daily run plans the missing partitions again.
- **Tie-out freshness check:** read-only; the next hourly run checks again.

### Partition horizon / retention

`JournalPartitionMaintainer` rolls forward automatically. Verify partitions: `\d+ journal_entries`. Lifecycle actions are in `partition_lifecycle_audit`. A non-empty `journal_entries_default` (DEFAULT_NONEMPTY audit row) means roll-forward fell behind — investigate before it blocks new partition ATTACH.

Partition DDL runs under `SET LOCAL lock_timeout` (`openbank.ledger.partition.lock-timeout`, default `5s`, must be > 0). `CREATE TABLE ... PARTITION OF` needs ACCESS EXCLUSIVE on `journal_entries`; if a long transaction holds a lock on it the DDL fails with SQLState 55P03 after the timeout instead of queueing every posting behind it. The pass records no success, so the `ledger-journal-partition-maintenance` liveness alert is what pages if it keeps failing; the next tick retries. Look for `55P03` / `partition maintenance failed` in the log and find the blocker in `pg_stat_activity`.

## Observability note: frozen-period refusals

With `openbank.ledger.period-lock.mode=enforce` every refusal increments `openbank_ledger_period_lock_decisions_total{outcome="refused"}` (tags `operation`, `period_type`) and the HTTP response carries `code=ACCOUNTING_PERIOD_FROZEN`. A fiscal-year refusal carries `ACCOUNTING_YEAR_CLOSED` and has no counter of its own; find it by the response code in access logs. This is documentation only: no alert rule is defined for either code, and a non-zero `refused` count is expected whenever a caller back-dates into a closed month.

## Tech-stack version matrix

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| PostgreSQL | 16 |
| Jackson | 2.17.2 |
| Hibernate Reactive (Panache) | via Quarkus BOM |
| SmallRye Reactive Messaging (Kafka) | via Quarkus BOM |

## Deploy / release

Per-service path-scoped CI (only changed services build). Release axis is owned by **release-please** from Conventional Commits — do not hand-edit `version.txt`/`CHANGELOG.md` (current release `1.2.0`). CD: ArgoCD tracks the deployment manifest image tag. Always take `--ours` for image-tag merge conflicts in GitOps.


### FINREP Pact fixture

Broker FINREP verification derives the reporting month from the selected contract requests and uses a dedicated test database. Fixture reset refuses foreign closed-period IDs and retains the immutable evidence trigger. Regression tests cover historical June 2026 and current June 2000 fixtures in both replay orders, including rejection of evidence DELETE. Production frozen-evidence validation is unchanged.

## Required synthetic journal origin

`POST /api/v1/journals/synthetic` applies the journal posting rules and requires a verified
synthetic origin. A caller without the trusted workload assertion receives HTTP 403 before
posting. Reusing an idempotency key across origin classifications returns HTTP 409. An older
ledger image has no synthetic posting route, so the transaction worker's synthetic request fails
before booking.

## Factoring journal accounts

Journals of the verified `openbank-factoring` client are accepted only when they are marked synthetic
and every line with a `subAccountId` matches a pair in `openbank.ledger.factoring-bindings`
(`CREDIT:<seller>,DEBIT:<debtor>`). The binding check applies to customer lines.
Before accepting a new factoring journal, the ledger also requires a customer sub-account
on every deposit-control line. This applies to the dedicated route, reserved keys and the
authenticated factoring client. A matching replay returns the stored journal without posting
again. If a new journal fails this check, verify the seller or debtor account and the reserve
liability mapping before retrying. Reconcile outstanding requests from older workers before rollout.
A missing sub-account on a deposit-control line answers 503 rather than 422, so an older factoring
worker keeps retrying instead of failing the operation; upgrade it to clear the retries.

Nothing is posted in either of these cases:

- **503, retryable:** the setting is missing, blank or malformed. Look for an ERROR naming
  `openbank.ledger.factoring-bindings` at pod start; it lists the malformed entries, and one of them
  stops all factoring journals. Correct the value in Git and roll the pods, because it is read at start.
  Factoring retries by itself, also for a journal that was already posted.
- **403, final:** the journal does not match a valid setting, or it is not marked synthetic. Compare the
  value with the accounts factoring is configured with and with the matching setting of
  transaction-service, and check that the client is in `OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS`. The
  refused operations then need to be resumed in factoring.

A repeated request for a journal that is already posted also gets the final 403 in two cases: its pair was
removed or changed after the posting, or the client is missing from the trust list. The stored journal
stays, but factoring records the operation as refused and it needs to be resumed there.

**Before you remove or change a pair, make sure no factoring accounting work is pending.** Set the value in
the same rollout as the image that reads it.

## Factoring posting intent rollout

The dedicated `/api/v1/journals/factoring` route records an intent in the ledger before posting and
checks it in the journal's database transaction. An exact historic replay can reserve the same
facts; a mismatch must remain refused. The existing generic Factoring writer is still compatible
and does not use this fence, so this release provides no global date-movement guarantee.
A generic writer can still commit while a dedicated writer is waiting on its intent. If the
Factoring operation is `FAILED` after a mismatch `409` and its local `journalId` is absent, do
not infer that the journal is absent. Read `GET /api/v1/journals/transaction/{transactionId}` using
the original transaction identity, compare the ledger's authenticated origin, amounts, accounts,
lines and date with the operation. Resume the same journal only after an exact match; otherwise
keep the operation blocked for reviewed accounting reconciliation. Never retry under a new key or date.

Deploy the ledger route to every pod and verify readiness before migrating the Factoring client to
it. Do not configure fallback to the generic route. A future date-movement feature additionally
requires a separately reviewed cutover that retires all unfenced writers and drains old in-flight
requests. Until then, an operation refused with `ACCOUNTING_DAY_CLOSED` stays refused under its
original accounting identity and date; do not generate a replacement key to get around the lock.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Switching the Kafka producer off per instance

`mp.messaging.outgoing.ledger-events-out.enabled` is backed by the `LEDGER_EVENTS_OUT_ENABLED` environment variable (default `true`). An instance with no Kafka bus, such as the pension co-instance, sets it to `false`, so no producer is built at boot; the `@Channel` emitter still injects. `lazy-client=true` does not achieve this, because the producer is still created at boot.

## Day-close participants: authorization (#13167)

`PUT /api/v1/ledger/accounting-days/{date}/participants/{participant}` authorizes as its own action,
`ledger.close.participate`, never `ledger.create`. `ledger_rest_ext.rego: close_participant_accounts`
maps each machine account to the ONE participant it may report for (interest, lending, billing, treasury); the use case
then checks the verified caller against `openbank.ledger.close.participants.<name>.principal`. Adding a
participant is therefore three edits that `check-close-participants.py` keeps in step: `rules.yaml:
close_participants`, the ledger `application.yaml` map, and the rego map entry (then regenerate the
bundles). Declared participants today: interest, lending, billing, treasury. Mode: `shadow`.

Billing joins as a close participant for its monthly cycle. It reports on its own identity, the
Keycloak client `openbank-billing` (`service-account-openbank-billing`), not on the shared
`openbank-services` principal its journals post with. The scoped `ledger.close.participate` grant for
`participants/billing` is that account's only ledger grant; it holds no `ledger.create` of its own.

Treasury joins as a close participant for its hourly deal accrual and the day's deal journals. It
reports on the identity it already posts journals with, the Keycloak client `openbank-treasury`
(`service-account-openbank-treasury`). Its map entry adds `ledger.close.participate` for
`participants/treasury` only; its existing `ledger.create` and nostro read grants are unchanged, and it
cannot report for any other participant.

## Offline historical FINREP replay

The build defines an explicit `historicalFinrepPactTest` task that replays one validated historical FINREP Pact artifact locally against the ledger provider. It is not broker verification: it never changes broker selectors, never publishes results, and refuses to run unless the supplied provider commit is a 40-hex SHA that is an ancestor of `origin/main`. It is not part of the default build.

## Synthetic transfer proof (#7284)

The dedicated `openbank-synthetic-transfer-verifier` client can read one synthetic journal
matching both configured fixture accounts, the CZK 0.01 amount and the requested transaction.
The account IDs come from the sandbox fixture configuration. The proof excludes ordinary
postings and refuses ambiguous or incomplete journal evidence.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

### Dedicated billing journal intake

The fee endpoint is disabled by default. A verified billing client, a reviewed authorization
grant for `ledger.billing.fee` and the dedicated endpoint switch are required to use it.
The generic journal route refuses the named billing client. An intent reserves the original
booking date and account mappings before posting, including a unique reversal slot. Retries
must use the same key and payload. The journal idempotency registry recovers a successful
posting if the response is lost. If the reserved accounting day closes
before a journal exists, the two actions differ:

- A reversal retried with the same key moves its intent to the open accounting day and posts there. If no
  later day is open yet, it returns `409` and the same key succeeds once one is. No manual step is needed.
- A charge stays refused with `409 ACCOUNTING_DAY_CLOSED`. Billing marks the fee as failed and it is
  re-billed under a new approved key (runbook 0033). Never repeat the original key to force it through.

An intent with a journal never changes its date.

For new CZK factoring entries Ledger checks the chart independently. Receivables use 1200, customer deposits 2100 and funding fees 4003. Only a liability on 2210 can carry the reserve. Funding credits it. Credit notes, recourse and reserve release debit it.

## Independent review of a pending request

**Scope.** `ledger.reverse`.

Match the original journal and reversal rationale. Verify the transaction service’s compensation workflow separately before rollout.

Use `/api/v1/journals/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `ledger.approval.read` and
PATCH with `ledger.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.ledgerDisposition` prepares the vote. Its staff session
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
