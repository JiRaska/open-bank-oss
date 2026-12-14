# openbank-settlement-service — operations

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

## Operator approval retention

The scheduler counts deleted approval rows after each transaction commits.
If a later batch fails, it reports the earlier deletes and leaves workflow
liveness unchanged.

## Audit backlog age refresh

The scheduler counts a published age observation, including an empty backlog.
A failed query preserves the last published value and the timestamp of the
last successful refresh.

## Stranded settlement gauges

The scheduler counts each refreshed gauge independently, including zero values.
If a later read fails, it keeps the observations already published and records
a degraded run without refreshing the last successful run timestamp.
