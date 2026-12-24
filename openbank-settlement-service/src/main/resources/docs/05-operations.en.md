# openbank-settlement-service — operations

## Container image

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Shared configuration defaults

This service's `application.yaml` does not declare the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Datasource password default

The deployed default for `quarkus.datasource.password` is a non-working sentinel, so a pod whose database Secret failed to mount fails authentication instead of booting on a credential baked into the image. The local-only password used by the dev compose stack and the test containers is set in the `%dev,test` profile block.

## Mutation-test scope

The advisory `pitest` lane mutates the domain model together with `SettlementService*`, `SettlementWorkflowImpl*` and `LedgerSettlementWorkflowImpl*`, and runs the corresponding application-use-case and workflow unit suites. Its mutation score covers the selected origination, protocol and saga/compensation decisions; application or workflow logic outside `targetClasses` remains outside its scope.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Workflow activities and calls to other services

Settlement activities run on Temporal threads and read and write the database on a Vert.x context. After a call to balance-service or ledger-service, the activity returns to that context before it continues, so the status write that follows a movement is made in the same attempt, whichever thread the answer arrives on (#18759).

A payee credit that balance-service refuses with 422 `ACCOUNT_NOT_CREDITABLE` is a definite refusal: the credit did not land, retrying cannot make a closed, frozen, or not-yet-active payee creditable, and the workflow reverses the debit instead of recording `BALANCE_STATE_UNKNOWN` (#19363). Any other failed credit reply stays an uncertain movement until it is reconciled.
