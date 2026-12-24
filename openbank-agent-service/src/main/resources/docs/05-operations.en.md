# Operations

## Build

```
./gradlew :openbank-agent-service:build           # compile + test
./gradlew detekt ktlintCheck koverVerify build     # the local gate before a PR
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

- **Packaging:** fast-jar (never uber-jar — Dockerfile.deploy COPYs `quarkus-app/` onto the golden runtime). Generic build/push: `openbank-infra/scripts/build-push-service.sh openbank-agent-service` (host-side `quarkusBuild`, not in-Docker Gradle).
- **Image:** see [`Dockerfile.deploy`](../../../../.github/workflows/Dockerfile.deploy) — fast-jar on the golden runtime.
- **DB:** Flyway migrations `V1`–`V6` apply at startup (proposal queue, kill-switch, audit outbox, merge records — see [04 — Data](./04-data.md)); the usual Flyway checksum/repair runbooks apply like for any JDBC service.

## Configuration (environment)

| Variable | Default | Purpose |
|---|---|---|
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | secret for the `openbank-services` client (resource server + outbound client-credentials) |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://localhost:8080/realms/openbank` | Keycloak realm issuer |
| `OIDC_TLS_VERIFICATION` | `required` | `%dev` relaxes it to `none` for a local plain-http Keycloak |
| `AGENT_DEFAULT_MODEL` | `mock-echo` | gateway default model id |
| `AGENT_MODEL_ENDPOINT` | `http://litellm.ai-platform.svc:4000/v1` | base URL of the `openai-compat` backend. Defaults to the in-cluster LiteLLM gateway, the only workload permitted to egress to a hosted LLM provider (ADR-0174/0175) — the same value the deployment sets. The registered model ids are gateway `model_name`s, not provider ids, so a direct-to-provider base URL does not serve them (#5736) |
| `AGENT_MODEL_API_KEY` | *(falls back to `GROQ_API_KEY`)* | key for the `openai-compat` backend. Deployed, this is the LiteLLM **virtual** key, not a provider key (OpenBao/ESO — never in git) |
| `GROQ_API_KEY` | *(empty)* | legacy/local-dev fallback for the above when talking to Groq directly |
| `AGENT_POLICY_ENFORCEMENT` | `advisory` | `advisory` (audit-only) or `block` (enforce DENY) — ADR-0031 D9 |
| `OPENBANK_REDTEAM_GITHUB_TOKEN` | *(empty)* | token for the ADR-0404 red-team finding router; **absent ⇒ routing is off** (the route returns `NOT_CONFIGURED`/`503`, nothing is dispatched) |
| `OPENBANK_REDTEAM_REPO` | *(empty)* | `owner/repo` the finding is dispatched to; absent has the same off/fail-closed effect as the token |
| `OPENBANK_REDTEAM_GITHUB_API_BASE` | `https://api.github.com` | GitHub API base for the `repository_dispatch` call |
| `BUILD_TIME`, `GIT_COMMIT` | `unknown` | provenance for `/api/v1/info` |

The committed config ships only the **offline `mock-echo`** provider, so build and tests need no network or API key. Real backends are added as `model-gateway.models` entries with no code change.

## Ports

| Port | Purpose |
|---|---|
| 8109 | application HTTP (`/mcp`, `/agent/*`, `/api/v1/agent-merge-records`) |
| 8085 | management — `/q/health/*`, `/q/metrics`, `/q/openapi`, `/q/openbank/docs` (root-path `/q`) |

## Health probes

- **Liveness:** `GET /q/health/live` (SmallRye Health).
- **Readiness:** `GET /q/health/ready`.
- Both on the management port 8085. Kubernetes probes target the management port.

## Observability

- **Metrics:** Micrometer → Prometheus at `/q/metrics`.
- **Tracing:** OpenTelemetry (Quarkus extension); log format carries `traceId` and `correlationId`.
- **AI observability:** every model completion and tool-call decision is an AI-attributed audit event (see [04 — Data](./04-data.md)); ADR-0031 D6 targets Langfuse on top of OTel for approval-without-edit-rate tracking (runtime, not in this module yet).

## Deploy & FinOps tier (ADR-0057)

- Cloud-agnostic substrate, GitOps via ArgoCD, scale-to-zero by default for the lowest tier the service's trigger allows ([ADR-0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md)).
- agent-service is **not** a money-path service, so it is **not** pinned to the always-on T0 tier. It is request-triggered (admin UI / MCP client) with no event-loop dependency, so it is a candidate for a **scale-to-zero** tier; the actual tier is **derived from measured traffic**, not hand-assigned, and the declared-vs-measured gate keeps it honest. (Exact tier: derived in CI — TBD here.)
- Stateless reasoning layer + no banking state ⇒ cold start is cheap; the owned evidence tables ([04 — Data](./04-data.md)) are ordinary Postgres data with no domain state to reconcile after a restart.

## SLO (proposed)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Objective | Target |
|---|---|
| MCP `tools/list` / `ping` availability | 99.9% |
| `/agent/chat` p95 latency | bounded by the model backend; the loop is capped at 5 iterations × 512 output tokens |
| Policy-gate decision (OPA reachable) | p95 < 50 ms |

The chat path latency is dominated by the upstream model; the free Groq tier enforces a ~12k tokens/min budget, which is why tool results are capped (`MAX_TOOL_RESULT_CHARS = 3000`). `ToolResultShaper` first narrows the main list tools to their key fields, then drops whole trailing rows and tells the model how many of how many it sees. MCP clients still receive the full result.

## Runbooks

### Assistant says "the model backend is temporarily unavailable"
The gateway degraded gracefully on a model error. Check: `AGENT_DEFAULT_MODEL`, `GROQ_API_KEY` presence, and the backend's status. A 429 / "rate-limited" message means the free-tier tokens-per-minute budget tripped — retry after a few seconds.

### Assistant says "those tools couldn't be reached"
A whole tool round errored (auth/connectivity). Verify: OIDC `openbank-services` client secret, the downstream service URLs (`quarkus.rest-client.*.url`), and that the downstream services are up. The loop stops offering tools after a failed round and answers in text — that is by design, not a crash.

### Every tool call is DENIED
Expected under `advisory` only if a tool is unmapped (deny-by-default) or no `X-Agent-Id` was asserted on `/mcp`. Under `block`: check the OPA sidecar (8181) is reachable and the `agents.yaml` charter bundle is loaded. If the **PDP itself is unreachable**, `block` mode now fails closed: every tool call is denied with the outcome `pdp_unavailable_denied` (counter `openbank.agent.policy.gate.decisions{outcome}`, ERROR log), including the scheduled oversight sweep. Under `advisory` the call still proceeds. Alert on that outcome and fix the OPA sidecar to restore agent tool calls.

### Flip enforcement on
Set `AGENT_POLICY_ENFORCEMENT=block` in the deployment env once an OPA sidecar is present in the target. No redeploy of code needed; the kill-switch / charter changes live in `agents.yaml` + OPA bundle.

### Recorded human merge ingest (ADR-0031 phase 3)
The `record-agent-merge` GitHub Actions workflow POSTs every merged agent PR to `POST /api/v1/agent-merge-records` with a `ROLE_MERGE_RECORDER` service credential. Ingest is idempotent by `prNumber`: a redelivered webhook inserts nothing (`ON CONFLICT DO NOTHING`) and returns `200` with the original record and `inserted=false`, with **no second audit event**. If merges are missing from the evidence: check the workflow run log first (a rejected or unauthenticated POST fails loudly there), then the ingest credential's role and the service's Postgres reachability.

## Red-team finding routing: claims and four-eyes

`POST /api/v1/redteam-findings/{id}/route` claims the finding in `agent_proposal.metadata` (`routing_claimed_at`) before dispatching, sets `routed_at` on success and removes the claim on failure. If a pod dies between the claim and the outcome, the claim stays; after **10 minutes** it is treated as stale and the next call reclaims it, so no manual repair is needed. A repeat or concurrent call within that window returns `409` and dispatches nothing. A dispatch that legitimately takes longer than 10 minutes could be repeated after reclaim. To retry a finding whose claim is held, wait out the 10 minutes; do not hand-edit the metadata.

Four-eyes: the authenticated principal that emits a finding is stored as `metadata.emitted_by`, and `ProposalService.decide()` refuses that same principal as approver (`409`, the same segregation-of-duties error as for `proposed_by`). An operator who emitted a finding needs a different operator to approve it.

## Version & release

Released component (`version.txt` present) — current `1.27.4`. Versioning is owned by release-please from Conventional Commits; do not hand-edit `version.txt` or `CHANGELOG.md`. API-contract bumps (`openapi.yaml: info.version`) are classified from the OpenAPI diff, independent of the release version (ADR-0048).

## AML service mTLS in production

The production AML REST client uses the named `aml-authority` TLS configuration and the AML service's client-authenticated listener on port 8443. The deployment supplies a client certificate and the private CA trust bundle; TLS 1.3 is required. If AML calls fail after rollout, check the client certificate and CA mount, the production REST-client URL, and the network policy path to that listener together. Local development and tests continue to use their HTTP fixtures; a passing local HTTP test alone does not prove the deployed TLS handshake.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Kafka consumer group override

The consumer group id and offset reset for this service's Kafka channels are not set as YAML keys in `application.yaml`, because SmallRye Config quotes dotted leaf keys and the connector never reads them. They are supplied by a properties-file override ConfigMap loaded through `QUARKUS_CONFIG_LOCATIONS`. The reference pattern for this is card-issuance-service's `party-events-in` channel; the `application.yaml` comments point at it. This is a documentation and comment change only. No configuration value or runtime behaviour changes.

## PR policy evidence reconstruction

Exact-head approval remains required for `codex/`. Other App merges can carry observed owner PR
intent only under an explicitly reviewed immutable first-parent policy blob; an unknown blob
requires source review and a normal PR, never a runtime exception. This is PR scope, not SHA
approval or certification of all historical controls. The producer checks integer schema version
2 plus `policyPrAuthorization: true` before using `/api/v1/agent-merge-records/app-policy` and
independently reads `policyAuthorization` back. The old `authorization` slot stays null for this
proof. Confirm the deployed backend, V8 migration and new UI before backfill; preserve original
observation times, investigate 409 conflicts, and retain policy evidence during rollback. Release
deployment holds only through their separately reviewed governance procedure after all conditions
are evidenced. Do not treat a green recorder workflow as proof that old missing rows were repaired.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Trace sampling

Head sampling is `parentbased_traceidratio` with the ratio read from
`OTEL_TRACES_SAMPLER_ARG` (set to 0.1 in the gitops env; 0.1 when unset), so about one
new root trace in ten is exported; a request that arrives with a sampled `traceparent`
stays sampled (#17923, ADR-0077). Alerts and SLOs read the Micrometer HTTP metrics,
which count every request regardless of sampling. Tests always record every span:
`openbank-libs-testing` pins `always_on` for the `test` profile.
