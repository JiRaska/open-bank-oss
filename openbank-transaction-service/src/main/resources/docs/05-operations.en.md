# Operations

## Build

```
./gradlew :openbank-transaction-service:build       # compile + test
./gradlew detekt ktlintCheck koverVerify build      # local gate before a PR
```

CI is path-scoped (only changed services build). The domain layer has **zero** framework imports. Coverage gate (Kover): line coverage ≥ 40 (`build.gradle.kts`); ratchet-only, never lower. Money-path services aim higher.

### Image

- **fast-jar only** — `Dockerfile.deploy` COPYs `quarkus-app/` onto the golden runtime. Never `uber-jar` (leaves `quarkus-app/` empty → crashloop).
- **Host-side build, not in-Docker Gradle.** Generic build: `openbank-infra/scripts/build-push-service.sh transaction-service`.

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Configuration (key env)

| Env | Purpose | Default (dev) |
|---|---|---|
| `POSTGRES_PASSWORD` | DB credential | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `OIDC_CLIENT_SECRET` | Keycloak client secret (OIDC + oidc-client) | placeholder |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | realm URL | `http://localhost:8080/realms/openbank` |
| `LEDGER_SERVICE_URL` | ledger REST client | `http://localhost:8101` |
| `BALANCE_SERVICE_URL` | balance REST client | `http://localhost:8103` |
| `FX_SERVICE_URL` | fx REST client | `http://localhost:8119` |
| `BUILD_TIME` / `GIT_COMMIT` | build metadata for `/api/v1/info` | `unknown` |

Ports: **8102** app, **8085** management (`/q`). Rate limit: `openbank.rate-limit.enabled=true`, `max-concurrent-requests=150`. Outbox poll: every 5 s, initial delay 5 s.

## Health probes

SmallRye Health is on the management interface (`/q`, port 8085):

- **Liveness:** `/q/health/live`
- **Readiness:** `/q/health/ready` (DB connectivity)
- **Metrics:** `/q/metrics` (Micrometer / Prometheus)
- **Record-only origin flag:** `openbank.transaction.record-only.require-journal-origin` (default `false`). Flip to `true` only after interest and billing both send `origin` when posting (factoring is synthetic-only and is refused without an origin whatever the flag) and `RecordOnlyJournalOriginMissing` has been quiet; from then a journal with no origin is 422 `journal_not_owned`. The historical backfill (#17825) cannot satisfy it (old journals have no origin) and needs its own separately authorized path.
- **Factoring bindings:** `openbank.transaction.record-only.factoring-bindings`, a comma-separated list of `TYPE:account` pairs factoring may record (`CREDIT:<seller>,DEBIT:<debtor>`). Unset, empty or with one malformed pair, every new factoring record gets a retryable 503 and nothing is written; interest and billing go on. A malformed value also logs an ERROR at boot that names the property and the bad entries. Correct the value in Git and roll the pods, because it is read at start; factoring then continues by itself. A record outside a valid configuration is a final 422. An identical replay returns the stored record whatever the setting says. **Before you remove or change a pair, make sure no factoring accounting work is pending:** a journal that is posted but not yet recorded would be refused for good, and the operation would have to be resumed in factoring.
- **Record-only refusals (ADR-0392):** `openbank_record_only_failures_total{producer,reason}` — producer `interest|billing|factoring`, reason `journal_not_found|journal_not_posted|ledger_unavailable|producer_not_configured` (retryable, 503) or `ledger_mismatch|type_not_allowed|journal_not_owned|producer_conflict|fact_mismatch` (terminal, 422/409); `journal_origin_missing` counts an ACCEPTED record whose journal had no ledger origin. All 30 series are registered at 0 at boot. Alerts `RecordOnlyTransactionTerminalFailure` (critical, any increase), `RecordOnlyTransactionRetrying` (warning, persisting 30m) and `RecordOnlyJournalOriginMissing` (warning, expected until all producers send `origin`) in `prometheus-rules-record-only.yaml`; triage: terminal `type_not_allowed` = the producer asked for a type outside its binding (a producer bug), or for factoring an (account, type) pair that is not configured; `ledger_mismatch` = compare the dead-lettered command with ledger `GET /api/v1/journals/{journalId}` (for factoring also a journal the ledger booked as real: check the taint header and the ledger trust entry); `producer_conflict` = namespace collision, escalate; `fact_mismatch` = same producer different facts or an id owned by an ordinary transaction; `producer_not_configured` = correct the factoring bindings (above); the other retryable reasons clear once ledger serves the journal. Never fix a refusal by posting.
- **Credit standing (#19363):** a booking with a target account is refused with `422` `TARGET_ACCOUNT_NOT_CREDITABLE` when account-service publishes `mayCredit: false` (`CLOSED`, `FROZEN`, `PENDING_ACTIVATION`, or a restriction). Unreadable standing is `503`, not a closed-account refusal. Rails that settle after a scheme acceptance must treat that `422` as terminal. A reverse applies the same refusal to the refund account before the original is marked `REVERSED`. A branch reverse still completes the committed route when standing cannot be read.
- **Docs:** `/q/openbank/docs` (this documentation)

OpenTelemetry traces export to OTLP `http://localhost:4317` (`service.name = openbank-transaction-service`).

## Serverless tier (ADR-0057)

Transaction-service is a **money-path** service, therefore **T0** by the `t0_baseline: money_path_services` rule (`rules.yaml`). T0 = always-warm, `min > 0` replicas. It is **not** a scale-to-zero candidate: it sits on the synchronous payment path (a cold start would add to a chain of sync ledger/balance calls). Demoting it below T0 requires an ADR-0030 threat-model update + 2 approvals.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target (proposed) | Notes |
|---|---|---|
| Availability | 99.9% | money-path |
| Initiate p95 latency | TBD | dominated by synchronous ledger + balance + (optional) FX calls |
| Outbox publish lag | < 10 s | dispatcher runs every 5 s |
| RTO / RPO | 15 min / 5 min | inherited platform target (see account-service pilot) |

Exact latency SLO numbers are TBD until measured in the sandbox; the saga's downstream calls have 2 s connect / 3 s read timeouts (`application.yaml`).

## Runbooks

### Outbox stuck (events not publishing)
1. Check `transaction_outbox` for rows with `status='FAILED'` and `last_error`.
2. The dispatcher wraps publish in a `@CircuitBreaker` — a tripped breaker pauses publishing; inspect logs for the breaker state and Kafka connectivity.
3. After Kafka recovers, FAILED rows are retried on the next poll (re-listed by `listProcessable`).

### Saga stuck in-flight
1. Find the payment in `transactions` with `status='PENDING'`. Do not use `payment_sagas`: nothing writes to it any more (V14).
2. Open the Temporal workflow `payment-{transactionId}`.
   - **Running:** it is still working or still asking the ledger, and it ends the payment itself. If the ledger is unreachable, restore the ledger first.
   - **Failed:** the last write of the payment status did not succeed, or the workflow stopped earlier. Nothing asks the ledger any more and the payment stays PENDING. Look up its journal in the ledger by transaction id (`GET /api/v1/journals/transaction/{transactionId}`); a person must decide how to finish it.
   - **Not found:** the workflow never started, or its history has expired. This does not prove that no journal exists. Check the ledger the same way and leave the decision to a person.
3. Do not reverse the journal of a PENDING payment by hand. The workflow never reverses a journal either: a payment whose journal stands belongs in COMPLETED.
4. A FAILED payment with a standing journal is an inconsistency that needs a person.
5. A hold left behind does not leak funds: balance-service expires a non-branch hold after the 1500 s TTL.

### Flyway checksum mismatch on startup
- Never rewrite an applied migration. If a checksum mismatch blocks startup, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the gitops env, let the DB settle, then remove it.

### V22 global-idempotency maintenance (#13231)
- A registered `BEFORE_EACH_MIGRATE` Flyway callback covers V22 and V29 and sets a transaction-local 5 s `lock_timeout`; the committed V22 bytes remain unchanged. This bounds lock acquisition, not the subsequent historical scan/backfill.
- Run V22 only under `docs/runbooks/transaction-v22-global-idempotency-maintenance.md`: exact approved subject/window, writer and retry barriers with drain, duplicate reconciliation, registry/trigger post-checks and branch-specific rollback are mandatory. Existing V22 history is a stop condition, not a reason for repair.

### V29 outbox cutover (#18418)

The same callback sets a transaction-local 5 s lock timeout for V29 and preserves its checksum. If lock acquisition fails, verify that V29 rolled back and retry only under the reviewed transaction outbox cutover runbook. Keep dispatch paused until the separate readiness and fencing checks pass.
- Repository tests do not satisfy the environment evidence record. The transaction deploy holds, ADR-0355 worker rollout and card backlog re-drive remain independent owner decisions.

### `transactions` partition horizon (#17101)
- `transactions` is RANGE-partitioned by `booking_date` per year. V25 pre-creates 2027/2028; `TransactionPartitionMaintainer` (`suspend` `@Scheduled`, `every: 24h`, cluster-locked) keeps current year + `openbank.transaction.partition.future-years` (default 2) created. Retention is audited only, never executed.
- Every action is recorded in append-only `partition_lifecycle_audit`. A `DEFAULT_NONEMPTY` row means bookings landed in `transactions_default`: the matching year partition can then no longer be created until those rows are moved out in a maintenance window. V25 fails the migration with an explicit message in that state instead of moving data.
- Partition DDL runs under `SET LOCAL lock_timeout` (`openbank.transaction.partition.lock-timeout`, default `5s`, must be > 0). `CREATE TABLE ... PARTITION OF` needs ACCESS EXCLUSIVE on `transactions`; a long transaction holding a lock on it makes the DDL fail with SQLState 55P03 after the timeout rather than queueing every booking behind it. The pass records no success (`transaction-partition-maintenance` liveness alert) and the next tick retries.
- A failed pass is rolled back as a whole, including partitions created and audit rows written earlier in the same pass. Success is recorded only after the commit, and the next tick plans the missing partitions again.
- A dead maintainer shows as `WorkflowLivenessStale` on `openbank_workflow_*{workflow="transaction-partition-maintenance"}`.

### FX rate unavailable
- Cross-currency initiate fails with `FxRateUnavailableException` when fx-service has no quote. Confirm `FX_SERVICE_URL` and fx-service health; same-currency settlements are unaffected (no FX leg).

### Rail settlement has no Kafka path
- Settlement from the payment rails reaches this service only over REST (sepa-payment `SettlementAdapter` calls transaction-service, ADR-0108). The former `payment.scheme-accepted` consumer, its channel, topic, DLQ and msg-override ConfigMap were removed on 2026-10-17 because no service ever produced to that topic. If a settlement is missing, look at the calling rail's REST client and the OIDC/OPA decision, not at Kafka lag or a DLQ.

### Reverse of a two-account booking

`POST /api/v1/transactions/{id}/reverse` refuses a completed booking that has both a source and a target account, unless the booking is in branch mode. The refusal is HTTP 422 and the original stays `COMPLETED`. A one-sided debit with no target account still reverses. Do not treat that refusal as a failed settlement: the payee credit is still in place, and a correction belongs with finance.

### Synthetic transfer origin

Transaction initiation stores the verified synthetic origin on the transaction and its outbox event.
The payment worker reloads that value before selecting the ledger posting route and carries it into
terminal events and reversals. Reusing an idempotency key across synthetic and ordinary origins
returns HTTP 409. Existing transactions have ordinary origin.

Before configuring a synthetic transfer journey, verify that every payment worker can read the new
column and that ledger serves the synthetic posting route for the trusted transaction workload.
During rollback, stop synthetic initiation and drain pending synthetic workflows with a compatible
worker before running a version that does not understand the origin column.

### Refund of an unauthorised payment (#15759)
- `dispute-refund-requests-in` stores each request from `openbank.dispute.events` in `dispute_refunds`; a schedule books it and reports on `openbank.transactions.dispute-refund.outcome`.
- `DISPUTE_REFUND_BOOKING_ENABLED` (default `false`) controls only the booking. While it is off, staff get the refund as `MANUAL_DUE`.
- One payment has at most one live refund, partial and manual ones included, and a refunded payment cannot be reversed.
- A posting the ledger refuses for good, and a transfer between two accounts of one customer, also go to staff as `MANUAL_DUE`.
- Each attempt to post a refund is one ledger call of at most 2 s. For an account in branch mode it is up to four such calls, about 10 s together. Temporal repeats it under the same idempotency key, with pauses growing from 2 s to 30 s.
- A refused request is decided again only under a higher `refundAttempt`, after dispute-service corrected the claim.
- A higher `refundAttempt` in any other state is answered but never booked: `MANUAL_DUE` again while a person owes the payment, otherwise `REFUSED`.
- Before the switch goes on, a retained Temporal worker built from an image with the refund code must be Current. An older worker retries a posting the ledger refuses for good without end, so the refund stays `BOOKING`. `temporal worker deployment describe --name payment-execution` must show the new image digest as the current build ID.
- Outcomes, `MANUAL_DUE` included, leave through the outbox. While `OPENBANK_OUTBOX_DISPATCH_ENABLED` is `false`, the dispute stays `REQUESTED`.
- Changing the switch also changes the worker manifest, which restarts each retained worker pod once.
- States, the full check and what to do: `docs/runbooks/unauthorised-payment-refund.md`.

## Deploy

GitOps via ArgoCD (sandbox tracks the deploy branch). For image-tag merge conflicts in gitops manifests, take `--ours` (the freshly-built tag), never blind `--theirs`. Verified-signature ruleset requires the commit email match the registered GPG key.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Synthetic own-account transfer admission (#7284)

`POST /api/v1/transactions/synthetic-transfer` requires the verified `openbank-edge` workload
and the request filter's synthetic decision. The method-scoped relay is disabled unless
`openbank.synthetic-transfer.relay-enabled=true`; the endpoint enforces this opt-in independently of the trusted-principal list.
It derives a fixed CZK 0.01 transfer and the
own-account exemption from the fixture request. The party, current Europe/Prague booking date
and direction form the daily idempotency key. The Edge sends that key as `Idempotency-Key`
and Transaction rejects any mismatch. A new outbound booking closes 305 seconds before bank
midnight, allowing the 300-second canary deadline plus a 5-second HTTP call. Same-day
returns can still book in that window. The durable origin controls the synthetic ledger route.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Independent review of a pending request

**Scope.** `transaction.reverse`.

Check the original transaction and reversal rationale. Verify the payment service’s automated reversal path separately before rollout.

Use `/api/v1/transactions/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `transaction.approval.read` and
PATCH with `transaction.approval.decide`. The role alone cannot authorize either call.

For `transaction.sweep`, the generic decision route checks the institution stored at
proposal time against the independent operator’s verified tenant. The original
operator must retry the exact sweep under the same institution. A pending sweep
without verified ownership requires a new proposal. Never infer the owner on retry.

For a reversal, the queue and both PATCH routes require the tenant recorded by this service
from the verified human maker's session. An unscoped legacy proposal cannot be decided.
The existing own-tenant operator rule additionally needs ROLE_OPERATOR on the independent
checker's session and an exact tenant match. ROLE_ADMIN alone does not satisfy this rule.
A vote concerns only that proposal. It cannot run the reversal or replace the maker's retry.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.transactionDisposition` prepares the vote. Its staff session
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
