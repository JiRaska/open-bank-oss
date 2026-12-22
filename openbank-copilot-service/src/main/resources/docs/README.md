# OpenBank Copilot Service API

Customer-facing AI assistant (mobile copilot), per ADR-0089.

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

The copilot's explicitly constructed error responses use `{"error": "..."}`. A 401 can also
come from authentication before the resource runs; that response is a shared libs-runtime
`ApiError` with `traceId`, `status`, `code`, `message` and `timestamp` rather than `error`.
The confirmation endpoint currently has no production token issuer; when one is added, callers
must treat unknown, malformed and already-removed expired tokens alike as 404. If a store still
returns a token whose `expiresAt` has passed, the endpoint returns 422. The split depends on
store timing; neither status is proof that an action was executed.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Trace-contract testing

`CopilotTraceContractIT` boots the service under its own test profile and asserts the span shape the
shared trace contract requires (see `openbank-libs/docs/trace-contract-testing.en.md`). Because that
second Quarkus application shares the test fork, `build.gradle.kts` raises the test task heap to
2 GiB; the setting affects tests only and changes nothing in the packaged service.

## Conversation store runs on the safe Vert.x context

`PostgresConversationStore.load` and `append` are plain functions called from `runBlocking` on a worker thread (the JAX-RS blocking worker, or the default worker pool for the streaming endpoint), so they bridge onto Vert.x through `runOnSafeVertxContext` (`openbank-libs-runtime`). That helper keeps every coroutine continuation on the safe duplicated context that Hibernate Reactive requires. The earlier bridge, `subscribeAndAwait` with `Dispatchers.Unconfined`, only started on that context. Callers are unchanged: the helper still wraps `subscribeAndAwait`, so it still refuses to block an event loop, and no caller runs on one. This was latent only: each bridged block is a single Panache chain with no awaited call from another thread in front of it, so no integration test was added beyond the existing `PostgresConversationStoreIT`. The erasure and retention methods are `suspend` and do not use the bridge.
