# Operations

## Recall approvals

Flyway V8 records the verified human submitter’s issuer-managed `tenant` on first insert
when the token also identifies a staff person (`person_id`). A replay keeps the original
scope. Payments predating V8, service submissions and payments without this evidence
remain unassigned. Keep the column during rollback and pause recalls on old binaries.

For a new test case, submit a fresh synthetic payment through the native API with an
authorised staff identity in the test tenant. Wait for settlement and use its payment ID.
The maker and a distinct authorised checker must both belong to that tenant. The checker
uses strong authentication. The maker retries the original command after approval.
If the tenant is absent, verify issuer provisioning and the original submission.
Never infer ownership from an IBAN, a request body, an approval or the current operator.

## Build

```
./gradlew :openbank-sepa-instant:build
./gradlew detekt ktlintCheck koverVerify build   # the local gate before a PR
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

Built via the `openbank.quarkus-service` convention plugin (ADR-0049 D1). Kover line-coverage floor **40%** (money-path baseline, ratchet-only; target 70%).

## Image & deploy

- **Always fast-jar, never uber-jar** — `Dockerfile.deploy` COPYs `quarkus-app/` onto the golden runtime; uber-jar leaves it empty → crashloop (repo gotcha).
- Host-side build, not in-Docker Gradle: `openbank-infra/scripts/build-push-service.sh openbank-sepa-instant`.
- Deployed via GitOps/ArgoCD.

## Serverless tier (ADR-0057)

**T0 — Always-on.** sepa-instant is in `rules.yaml: money_path_services`, and the submit path is a **synchronous money hop where cold-start latency is unacceptable** (sub-10s settlement). Per [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md): `minReplicas ≥ 1`, **never scales to zero**, full availability. A T0→lower demotion would need an ADR-0030 threat model + 2 approvals — money path is sacred.

## Ports & endpoints

- **App:** 8127 (HTTP). Security headers set globally (HSTS, CSP `default-src 'self'`, X-Frame-Options DENY, nosniff, etc.).
- **Management:** 8085, root path `/q` (health, metrics, docs).
- Swagger UI: `/api/docs`.
- Docs-as-Service: `/q/openbank/docs` (ADR-0019).

## Health probes

SmallRye Health (`quarkus-smallrye-health`) on the management port:
- `/q/health/live` — liveness.
- `/q/health/ready` — readiness (includes the reactive datasource).

## Observability

- **Metrics:** Micrometer → Prometheus (`/q/metrics`).
- **Tracing:** OpenTelemetry OTLP → `:4317` (resource attribute `service.name = openbank-sepa-instant`).
- **Logs:** JSON console (`quarkus.log.console.json = true`) in non-dev; plain text in `%dev`.

## SLO (money-path, indicative)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._

| Indicator | Target |
|---|---|
| Submit→decision latency (incl. screening) | < 10 s (execution-timeout = 10 s) |
| Availability | T0 always-on; aligns with money-path continuity |
| RTO / RPO | 15 min / 5 min (platform default, see ADR-0057/DORA) |

## Configuration knobs

| Property | Default | Meaning |
|---|---|---|
| `openbank.sct-inst.execution-timeout-seconds` | 10 | watchdog deadline armed when a payment goes PROCESSING |
| `openbank.sct-inst.recall-window-days` | 10 | recall window |
| `openbank.rate-limit.max-concurrent-requests` | 500 | concurrency cap |
| `openbank.resilience.circuit-breaker.*` | vol 20 / ratio 0.3 / succ 10 / 5 s | screening-hop breaker |
| `openbank.resilience.retry.*` | 2 / 100 ms / 50 ms jitter | retry |
| `openbank.resilience.timeout.value-ms` | 10000 | call timeout |
| `AUTHZ_ENFORCE` | false | OPA advisory vs enforce (ADR-0034) |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | sanctions REST client |
| `AML_SERVICE_URL` | `http://localhost:8117` | aml REST client |

Secrets (`POSTGRES_PASSWORD`, `OIDC_CLIENT_SECRET`) come from the environment; the `CHANGE_ME_LOCAL_DEV_ONLY` defaults are dev-only placeholders.

## Runbooks

### Payments stuck in PENDING
A surge of `PENDING` means the screening gate is holding payments — either genuine REVIEW outcomes or, more likely, **sanctions-service is unreachable** (fail-closed, ADR-0032 §C). Check sanctions-service health and the circuit-breaker state. Each held payment has an open AML case (`AML_HOLD` or `SCREENING_UNAVAILABLE`); resolve via aml-service / compliance ops. Payments are persisted, never lost.

A `PENDING` row with `scheme_dispatched_at` set may already have been sent. Do not resubmit it. A timeout, a connection reset, or a pending pacs.002 (`RCVD`/`ACSP`) leaves that claim in place (`SCHEME_UNAVAILABLE` or `SCHEME_PENDING`). Only a failure that proves nothing left — connection refused, unknown host, open circuit breaker, or a local build failure — clears the claim, and a retry of the same idempotency key may submit the same payment id while the instant time limit is still open. A screening hold has no claim and is not submitted on retry.

### Event publish lag
In the #12181 source candidate, payment and event row commit together; `SctInstOutboxDispatcher` retries delivery to `openbank.sepa.instant.events`. First verify the deployed revision and Flyway V5 before using the outbox procedure: this branch alone is not rollout evidence. Check the `sct_inst_outbox` PENDING/FAILED backlog, relay health and broker availability. A `DEAD` row is terminal and requires an owner-reviewed disposition under the [outbox recovery runbook](../../../../docs/runbooks/sepa-instant-outbox-recovery.md); a zero processable backlog does not prove delivery. Retries are at-least-once: a broker acknowledgement before `markSent` can duplicate the Kafka record with the same `ce-id`. Deploy and verify the audit consumer's `ce-id` deduplication before enabling this producer's relay; a source change alone does not prove that order or repair historical gaps.

### Flyway checksum mismatch on startup
Caused by a rewritten applied migration. Temporary fix: set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the GitOps env, then remove once the DB is settled. Never rewrite an applied migration.

### Execution timeout
Payments in `PROCESSING` past `execution_timeout_at` are surfaced by `findTimedOut` (partial index) and transitioned to `TIMEOUT` with a `SctInstPaymentTimeout` event.

## AML service mTLS in production

The production AML REST client uses the named `aml-authority` TLS configuration and the AML service's client-authenticated listener on port 8443. The deployment supplies a client certificate and the private CA trust bundle; TLS 1.3 is required. If AML calls fail after rollout, check the client certificate and CA mount, the production REST-client URL, and the network policy path to that listener together. Local development and tests continue to use their HTTP fixtures; a passing local HTTP test alone does not prove the deployed TLS handshake.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Settlement calls to transaction-service

Settlement is requested through the shared `TransactionClient` facade of the generated `openbank-client-transaction` module (ADR-0319), which is now the one place that interprets transaction-service's HTTP answer. A 2xx status is proven from the response line before any body is read; only HTTP 201 with a readable body that matches the request (type, source account, amount, currency, rail, instruction type) is accepted, and `COMPLETED` is settled while `PENDING`/`PROCESSING` is thrown as uncertain by the facade and retried. Everything else - 409, 400/422, other 2xx codes, an unreadable or mismatching body, and any 3xx/401/403/404/5xx or connection failure - ends as `SettlementUnavailableException`, so the payment is retried with the same idempotency key (`sct-inst-settlement-<paymentId>`) and the retry replays the same booking instead of creating a second one. No configuration changed.

## Payment type on pacs.008 (#13663)

This rail constructs SCT Inst messages with `PmtTpInf/SvcLvl/Cd=SEPA` and
`PmtTpInf/LclInstrm/Cd=INST`. The shared builder places the block after `PmtId`; the existing
pre-submit XML-schema validation checks the resulting message before the gateway call.
This changes the outbound scheme message, not the payment API, booking keys or retry policy.
Use the normal reviewed release and rebuild the shared-library consumers; source and local
simulator tests do not prove acceptance by a deployed external scheme gateway.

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

## Payment limits before scheme dispatch

`SCT_INST_PAYMENT_LIMITS_ENABLED` defaults to false. Enable scheme submission first. Verify the account-service endpoint,
this rail's own machine identity and approved EUR limits before enabling the check. A payment with
no usable answer stays unsent and opens a `LIMIT_UNAVAILABLE` case. The instant time limit counts from the creation
of the payment, screening included: a limit answer that arrives after it ends the payment as `TIMEOUT` and releases the
amount. An explicit refusal ends the payment. Retry under the original ID only
when there is proof that no request left. Pending and ambiguous outcomes keep the amount reserved.
Confirm acceptance even if downstream booking is delayed. Only a proven rejection releases the amount.

For rollback, pause new submissions, reconcile open reservations against scheme evidence, then disable
the rail switch. Resolve failed confirmations and releases by payment ID through the originating rail.

Supply `ACCOUNT_SERVICE_URL` when deploying this client. Recheck the execution budget after a late answer.

## Independent review of a pending request

**Scope.** `sctInstPayment.recall`.

Match the recall to its original instant payment. A positive vote gives no evidence that funds have been returned.

Use `/api/v1/sepa-instant/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `sctInstPayment.approval.read` and
PATCH with `sctInstPayment.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.sepaInstantDisposition` prepares the vote. Its staff session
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
