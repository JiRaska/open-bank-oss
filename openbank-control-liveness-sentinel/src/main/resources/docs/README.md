# openbank-control-liveness-sentinel

Checks whether declared control workflows have run successfully within their expected intervals.

## Interface

This module has no committed OpenAPI contract. Its endpoints and scheduled workflows are internal; consult the source and the service runbook for their current behavior.

## GitHub proposal egress

The proposal adapter sends requests for the configured GitHub API URL through `SafeHttpClient`. `openbank.egress.allowed-hosts` defaults to `api.github.com`; a different GitHub API host must be explicitly allowed. The client checks resolved addresses, pins a public connection while retaining the hostname for TLS verification, and refuses redirects. Keep the allowlist limited to the intended external API host.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Trace continuity into Temporal

The fleet `WorkflowClientOptions` (built by `TemporalClientProducer` in `openbank-libs-temporal`) register an OpenTelemetry context propagator, so the check workflow and its activities run in the trace of whoever started them. `TemporalTracePropagationTest` proves an activity sees the caller's trace id, and that without the propagator it sees none. The trace test uses the OpenTelemetry API version managed by the Quarkus platform.

## Scheduler heartbeat

The scheduler registers the workflow-liveness heartbeat `liveness-sentinel-check` at startup. The success is recorded at the END of a check run, by the `RecordRunOutcomeActivity`, and only when the run is conclusive (`CLEAN` or `FINDINGS`); a fire skipped because Temporal is disabled, or a run that could not read its signals, does not count. The sentinel cannot watch itself, so `LivenessSentinelHeartbeatAbsent` (in `prometheus-rules-workflow-liveness.yaml`) alerts when that series is missing for 30 minutes.

## Query failures are inconclusive, never clean

A Prometheus query that fails is a `Failed` result, not an empty answer: "no signals" and "could not look" are different facts. Collection of a mechanism is retried 3 times; when it still fails, the mechanism is listed in the report's `inconclusiveMechanisms` and the run outcome is `INCONCLUSIVE`. The failure is logged with its exception class and stack. Two counters are registered at 0 at startup: `openbank_sentinel_query_failures_total{query}` (tag = bare series name or `other`, for diagnosis) and `openbank_sentinel_run_outcome_total{outcome=clean|findings|inconclusive}`. `LivenessSentinelBlind` pages on an inconclusive run within 2 days; see `docs/runbooks/liveness-sentinel-blind.md`.

The Prometheus REST client methods return `CompletionStage`. The reactive client treats only `CompletionStage` and `Uni` as asynchronous. Any other return type, `CompletableFuture` included, makes it a blocking call, and on the Vert.x event loop where the collect activity runs, that throws `BlockingNotAllowedException` (null message) for every query. `PrometheusQueryRealClientIT` drives the real client against a fake Prometheus to guard this.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Activities run on the safe Vert.x context

Temporal invokes the Collect, Detect and Diagnose activities on plain worker threads. Each one bridges onto Vert.x through `runOnSafeVertxContext` (`openbank-libs-runtime`). That helper keeps every coroutine continuation on the safe duplicated context that Hibernate Reactive requires, including the continuation after an awaited HTTP call.

The earlier bridge, `subscribeAndAwait` plus `Dispatchers.Unconfined`, only started on that context. After `Diagnose` awaited the LLM gateway it resumed on the HTTP client's thread, and saving the finding failed with "requires a safe (isolated) Vert.x sub-context". `DiagnoseSafeVertxContextIT` reproduces that against a real database.

The Prometheus and GitHub adapters rethrow `CancellationException` ahead of their catch-alls. A cancelled activity stops instead of degrading to a failure value and carrying on to its next side effect.
