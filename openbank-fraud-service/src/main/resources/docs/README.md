# Fraud Service API

Real-time transaction fraud scoring (ADR-0084).

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Integration test setup

Under the `%test` profile, Kafka output from `fraud-outbox-out` and outbox dispatch are disabled by default. `TransactionSignalConsumerBootIT` uses its Testcontainers resource to enable the output channel while it checks the broker-backed consumer path. These settings apply only to tests; production outbox configuration is unchanged.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Model-card enforcement switch

`openbank.ml.require-signature` (default `false`, advisory) makes the ONNX shadow model fail closed
on a missing or mismatched ADR-0141 model card. It reaches `OnnxFraudModel` through its `@Inject`
constructor; `OnnxRequireSignatureWiringIT` boots the service with it set to `true` and proves a
bad card is refused while the shipped card loads. No deployed environment sets it today.
