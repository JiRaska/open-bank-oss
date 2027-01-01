# Operations

## Build & run

```bash
./gradlew :openbank-copilot-service:build
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

HTTP port **8131**. The service is gated off by the `copilot-assistant` feature flag / `copilot.enabled`.

## Logging of proposal tokens

A proposal token id (`ProposalToken.id`, the `{tokenId}` of
`POST /api/v1/copilot/actions/{tokenId}/confirm`) is a one-time capability, so it is never written to
a log in the clear. The token stores (in-memory and Redis), the confirm endpoint and its policy-deny
path log a stable, non-reversible reference instead:

```
token_ref=ptk_<first 12 hex chars of SHA-256(token id)>
```

The same token always yields the same `token_ref`, so the store, confirm and deny lines of one
proposal still correlate. To find the lines for a token id you hold, compute its reference with
`ProposalToken.logRef(id)` and search for that. `ProposalTokenLogRefTest` fails the build if a
production log format reintroduces a raw `token=` / `tokenId=` field.

Note: nothing in `src/main` issues a proposal token today (#5900), so these lines appear only in
tests until the confirm path is wired.

Operational proposal and policy diagnostic logs contain outcomes and the hashed token reference, never customer subjects, tool names, policy reasons or deserialisation payloads. Attributed audit events remain a separate record: they retain actor/resource attribution and the audit payload fields required to explain the decision. Exception messages and stack traces are omitted from these diagnostic paths because they can contain request data. HTTP status, token TTL and generated action ids remain available for diagnosis.

The same rule covers the model/tool degradation path and the `party-events-in`
consumer: a failed model or tool call logs only the exception class (its message
can echo tool-call arguments or model output), and an unparseable or invalid
party event logs only its length and the exception class — never the payload,
and never the Jackson exception itself, whose message embeds a payload excerpt.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

`CopilotErrorBodySpecConformanceIT` checks that the 501, 403, 404 and 422 error responses match the error-body schema in `openapi.yaml` (#14525). The authenticated cases use `@TestSecurity`, so the module carries `quarkus-test-security` as a test-only dependency; nothing in the shipped service changes.

## AI-generated reply marker (EU AI Act Art. 50(1))

Every `ChatReply` from the non-streaming `POST /api/v1/copilot/chat` (answers, refusals and error fallbacks alike) carries
`aiGenerated: true` and a short Czech `disclosure` string (API contract 1.6.0, additive). Clients must make
the marker visible to the customer. Not done yet: the system-prompt rule to state it is an AI when asked
(needs a new prompt version and a live eval re-recording) and rendering the marker in the mobile app.

Stream (`POST /api/v1/copilot/chat/stream`): the same marker is sent as response headers on every outcome,
`X-AI-Generated: true` and `X-AI-Disclosure` (the same Czech text, UTF-8 percent-encoded), before the first
event (API contract 1.7.0, additive). Headers are used because existing stream clients render every
`data:` line as reply text, so an inline element would be shown to the customer, while an unread header is
ignored. Not done yet: localisation of the disclosure, and reading the headers in the mobile app.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Proposal input validation (#16748)

`propose_payment` checks the payee IBAN with libs-domain `Iban.isValid` and the currency with `CurrencyCode.isCanonical`. An absent currency defaults to CZK; a present but unknown or withdrawn one is an error and is never replaced with CZK. `propose_fx_conversion` applies the same currency check.

## Inbound OIDC has no client-id

The inbound `quarkus.oidc` block names no `client-id`. A client-id makes Quarkus introspect any token it cannot verify against the JWKS as that client, and without a `credentials.secret` Keycloak answers `401 invalid_client`. This service validates signed JWTs locally against the JWKS, so no client identity is needed (the outbound `oidc-client` is separate and unchanged). Guard: CI gate `oidc-inbound-introspection-secret`.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Balance read contract

The balance tools read `GET /customer/v1/balances/{accountId}`, which answers `{"balances": [...]}`. The shape is
pinned by `pacts/openbank-copilot-service-openbank-customer-edge.json`. A body without `balances` is an error; it
is never reported to the customer as an account without balances.
