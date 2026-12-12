# openbank-devops-agent

Runs development-operations analysis and records reviewable findings.

## Interface

The internal REST contract is published in `openapi.yaml`. Authenticated readers can inspect the current delivery overview and persisted shadow history; sampling and measurement semantics are documented in `08-delivery-shadow.en.md`. Mutating finding and analysis operations remain admin-only.

## GitHub API egress

The metrics and remediation adapters use `SafeHttpClient` for the configured GitHub API URL. `openbank.egress.allowed-hosts` defaults to `api.github.com`; deployments using a different GitHub API host must explicitly list that hostname. The client checks resolved addresses and connects to a pinned public address, keeps the hostname for TLS verification, and does not follow redirects. A refused request does not justify adding an internal address to the allowlist.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Prometheus client

The Prometheus REST client methods return `CompletionStage`. The reactive client treats only `CompletionStage` and `Uni` as asynchronous. Any other return type, `CompletableFuture` included, makes it a blocking call, and on the Vert.x event loop where the collect activities run, that throws `BlockingNotAllowedException` for every query. The adapter logs the failure and the signal reads 0.0. `PrometheusQueryRealClientIT` drives the real client against a fake Prometheus to guard this, and the `rest-client-async-return-type` gate rejects the return type fleet-wide.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Consumer-driven findings contract

The Admin UI consumer contract calls the real `/api/devops/insights` BFF handler against a
Pact mock server for `GET /api/v1/devops/findings`. It covers an empty list and an active
finding, including nullable fields. A separate consumer test refuses an anonymous caller
before any provider request.

Provider verification runs the real HTTP resource with PostgreSQL-backed provider states.
The local verifier reads the generated Pact; the broker verifier uses `@PactBroker` with
pending Pacts disabled. A local pass does not publish a broker result and does not establish
`can-i-deploy`. Those verdicts must name the exact verified provider and consumer versions.
Adding this contract does not enable delivery shadow sampling or qualify an older image.
