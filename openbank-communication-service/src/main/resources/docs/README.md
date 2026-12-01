# OpenBank Communication Service

Manages communication personas and versioned styles used by communication flows.

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Mobile UI messages

The `customer-copilot` style supports `uiMessages`, a map of approved Czech (`cs.`) and English (`en.`) mobile status copy. The editor presents 166 supported message keys, with at most 240 plain-text characters per language and key (332 entries in total). Other personas, unknown keys, blank values, markup, placeholders and control characters are rejected. Omitted keys leave the mobile app's bundled wording in effect. Payment instructions for an unknown transfer outcome remain fixed in the app and cannot be edited here.

Messages share the style version's existing draft, lint, review, publication and retirement lifecycle. They do not change payment outcomes, retry permissions or security decisions. Editors read `/api/v2/personas/{personaKey}/editor-state`, which atomically returns the current copy and last publication generation. The additive database migration gives existing versions an empty message map. The v2 editor carries the generation into `basePublishedVersion` on each draft (`0` only when no version has ever been published). After explicit retirement the current copy is null, but the generation remains the retired version; an older draft cannot become valid again. Draft version numbers are allocated under the persona lock, so concurrent editors receive distinct versions. Publication compares the base with the last publication generation under the same lock and returns HTTP 409 if it changed; the current text stays published. Drafts created before the base-version migration have an unknown base and must be recreated before publication. To roll back the migration, drop the base-version check constraint and column after rolling back the application.

Style draft, submit, publish and retire writes use `/api/v2/personas` because requiring a draft base breaks the old write contract. Existing consumers continue reading `/api/v1/personas/{personaKey}/published` unchanged.

## Build-time wiring

- **Four-eyes approval store.** `openbank.approval.store: redis` in `application.yaml` makes libs-runtime's `RedisApprovalStoreProducer` supply the Redis-backed `ApprovalStore`. It is read at build time; removing it removes the bean, and the service then fails `quarkusBuild` instead of silently running without four-eyes. The deployed Redis host comes from `QUARKUS_REDIS_HOSTS` on the workload, never the `localhost` default.
- **OPA policy decision point.** `openbank.authz.opa-pdp-producer.enabled: true` makes libs-runtime's `OpaPolicyDecisionPointProducer` supply the OPA sidecar client, configured by `opa.url`, `opa.path` and `opa.timeout-ms` (default 500 ms). It is read at build time.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

### Published-copy consumer contract

Customer-edge's Pact consumer test exercises the real app-copy adapter for a published
version with locale messages and for a 404 that clears cached overrides. Communication's
folder verifier replays the generated contract through the real HTTP server and PostgreSQL
publication state. The separate broker verifier runs in the normal main provider-contract
lane and publishes results for the exact provider version. Local folder replay is not broker
publication, deployment or customer delivery evidence. Fixtures never publish live content.
Rollback removes the test wiring together; strict reconcile must still reject missing Pact
source evidence rather than accepting empty contracts or an absent-participant exception.

Provider publication fixtures run in a dedicated Quarkus test profile with their own real
PostgreSQL resource; they cannot advance publication versions used by the ordinary HTTP
integration suite. Provider verification also exercises forbidden-role and unauthenticated
reads through the real HTTP endpoint. Consumer declarations explicitly identify both Pact
participants, so the normal scope/drift checker can discover the generated contract.

## Typed business errors

Six not-found/conflict exceptions use libs-runtime's `DomainExceptionMapper` (ADR-0326). Their bodies preserve the exact legacy `error` text and caller-safe message, with the same text in `message` and `detail`. They add `type`, `title`, `status`, `instance`, `code`, `correlationId`, `traceId`, `retryable=false`, and a current `timestamp`; `instance` is `urn:openbank:error-occurrence:<correlationId>` and `traceId` equals `correlationId`.

| Exception | HTTP | Stable `code` |
|---|---:|---|
| `PersonaNotFoundException` | 404 | `COMMUNICATION_PERSONA_NOT_FOUND` |
| `StyleVersionNotFoundException` | 404 | `COMMUNICATION_STYLE_VERSION_NOT_FOUND` |
| `StyleVersionConflictException` | 409 | `COMMUNICATION_STYLE_VERSION_CONFLICT` |
| `PlaybookVersionNotFoundException` | 404 | `COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND` |
| `PlaybookVersionConflictException` | 409 | `COMMUNICATION_PLAYBOOK_VERSION_CONFLICT` |
| `GoldenSetEntryNotFoundException` | 404 | `COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND` |

Responses remain `application/json` by default. A caller requesting `Accept: application/problem+json, application/json` receives the same document as `application/problem+json`; problem-only `Accept` is not a new endpoint media type. The four validation/lint mappers deliberately retain their existing 400 bodies, including lint's string-valued `violations`.
