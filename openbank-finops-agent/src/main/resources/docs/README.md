# openbank-finops-agent

Runs infrastructure-cost analysis and records reviewable findings.

## Interface

This module has no committed OpenAPI contract. Its endpoints and scheduled workflows are internal; consult the source and the service runbook for their current behavior.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Prometheus client

The Prometheus REST client methods return `CompletionStage`. The reactive client treats only `CompletionStage` and `Uni` as asynchronous. Any other return type, `CompletableFuture` included, makes it a blocking call, and on the Vert.x event loop where the collect activities run, that throws `BlockingNotAllowedException` for every query. The adapter logs the failure and the signal reads 0.0. `PrometheusQueryRealClientIT` drives the real client against a fake Prometheus to guard this, and the `rest-client-async-return-type` gate rejects the return type fleet-wide.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Activities run on the safe Vert.x context

Temporal invokes activities on plain worker threads, so each one bridges onto Vert.x through `runOnSafeVertxContext` (`openbank-libs-runtime`). That helper keeps every coroutine continuation on the safe duplicated context that Hibernate Reactive requires, including the continuation after an awaited call that another thread completed. The earlier bridge, `subscribeAndAwait` with `Dispatchers.Unconfined`, only started on that context. Here it applies to the metrics-collect activities and to diagnose and propose. Only diagnose and propose persist anomalies, after awaiting the LLM; the collectors do no persistence and were latent only. If the bridge is broken, a reactive save that follows an awaited call fails with the message `The current operation requires a safe (isolated) Vert.x sub-context`; the activity then fails and Temporal retries it, so the finding stays unsaved. `DiagnoseSafeVertxContextIT` drives the real activity from a plain worker thread against a real database.

Cancellation: the Prometheus query adapter returns an empty result on failure. It now rethrows `CancellationException` first, so a cancelled collection is not recorded as a quiet metric.
