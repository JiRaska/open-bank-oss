# OpenBank Loyalty Service

The Lístek ledger (ADR-0282).

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Shared configuration defaults

This service's `application.yaml` does not declare the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Contract testing

`src/test/kotlin/com/openbank/loyalty/contract/ReferralQualifiedMessagePactConsumerTest` pins the
`openbank.referral.qualified.v1` message contract this service consumes to earn Lístky (ADR-0310 D3):
the `Qualified` literal, `referrerPartyId`, and `inviteId` — the invite id being the earn's
idempotency key. The generated pact is committed to `pacts/` and replayed by the provider in
openbank-referral-service on every pull request.

## Trace-contract testing

`LoyaltyTraceContractIT` boots the service under its own test profile and asserts the span shape the
shared trace contract requires (see `openbank-libs/docs/trace-contract-testing.en.md`). Because that
second Quarkus application shares the test fork, `build.gradle.kts` raises the test task heap to
2 GiB; the setting affects tests only and changes nothing in the packaged service.

## Party erasure tests (ADR-0118)

Party-service still lists this service under `not-handled` and expects no erasure report from it.
The packaged application has no connection to the party erasure topic. Only the test fixture delivers
`PARTY_ERASED` in memory to the handler. The integration tests use PostgreSQL to verify the changes,
rollback and the response. A failed database step rolls back the transaction. If the response fails
after commit, the same event can be delivered again.

In this test, the ledger and grants use separate random replacement ids. Ledger totals stay intact
under ADR-0282. Each grant loses its client-supplied key. An entry in `erased_parties` blocks a concurrent or
late write under the original id.

Before connecting the service, the owner must decide how to handle loyalty events and outbox rows
that still carry a party id, including pending and dead-letter messages.
A separate rollout decision covers service reporting, replay of earlier erasures and monitoring.
See `docs/runbooks/party-erasure.md`.
