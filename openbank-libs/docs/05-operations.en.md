# 05 — Operations

## Modules and builds

The root `openbank-libs` module is a compatibility umbrella: it re-exports `openbank-libs-domain` and `openbank-libs-runtime`. New services depend on the module they need. The domain module holds framework-free primitives; the runtime module contains Quarkus adapters and `/q/openbank/docs`.

```bash
./gradlew :openbank-libs-domain:build :openbank-libs-runtime:build :openbank-libs:build
./gradlew :openbank-libs-domain:test :openbank-libs-runtime:test
```

Use the root Gradle build for service integration. The source of truth for Kotlin and Quarkus versions is `openbank-libs/gradle/libs.versions.toml`; the Gradle wrapper defines its own version. Read those files for current values rather than copying a version table into this document.

## Service documentation

Every runnable service using `openbank.quarkus-service` gets a generated `00-build.md` from its own `version.txt` and committed `openapi.yaml` during `processResources`. The generated page is part of the service JAR. Authored chapters belong in `<service>/src/main/resources/docs/` and are packaged alongside it. The service publishes the resulting index and Markdown at `/q/openbank/docs`; the index includes its release version, build time, and Git commit.

The Gradle `verifyServiceDocs` task checks the packaged build facts and runs through `check` in CI. The PR gate requires an authored documentation change when production service inputs change. A generated build page proves provenance and availability; the authored chapters explain behavior and must be reviewed with code.

`openbank-libs` has no running endpoint of its own. Its `docs/` directory is copied into the Admin UI image. That page is therefore a snapshot of the Admin UI build, while service pages come from the running service images.

## Releases and diagnosis

Services use their own `version.txt` and release-please configuration. Do not infer a service release version from the shared library module version. Inspect `/api/v1/info`, `/q/openbank/docs`, and `/q/openbank/docs/_meta` on the deployed service to identify the running version, source commit, and document digest. A document unavailable in Admin UI can mean the service is not deployed or its endpoint is unreachable; it does not prove that the source tree lacks documentation.

## Startup warm-up and readiness (#11890)

Every service built on `openbank-libs-runtime` warms the JVM before it reports ready. After `StartupEvent`, `StartupWarmup` runs on its own thread: Jackson round-trips, a `select 1` on the reactive pool if present, and self-calls to `/api/v1/info` and to `openbank.warmup.protected-path` without a token (a 401 in production, which still exercises the security filters). `WarmupReadinessCheck` stays DOWN until it finishes and reports UP after `openbank.warmup.max-duration` (default 20s) in every case, so Argo Rollouts routes traffic only to a warm pod and never holds one out forever.

Why: in the sandbox every slow request over 48h was the first request after a pod start (1–2 s vs 17–60 ms). Measured first-request median with the warm-up: 967 ms vs 2622 ms without.

The reactive pool warm-up resolves `Pool.query` and `Query.execute` through constant public API names. This permits native-image reflection analysis while keeping the SQL client optional for services without a reactive pool.

Config: `openbank.warmup.enabled` (default true, off in `%test`), `openbank.warmup.max-duration`, `openbank.warmup.json-iterations`, `openbank.warmup.http-iterations`, `openbank.warmup.protected-path`. Each step logs `warm-up step <name>: <ms>`; a step failure is logged and does not stop the others.

## Safe XML and outbound TLS

Parse untrusted XML through `SecureXml` in `openbank-libs-domain`. Its DOM, SAX, StAX, schema and transformer factories disable external entities and DTD access; DOM and SAX reject a DOCTYPE entirely. Production parsers must not instantiate their own JAXP factories. `SecureXmlTest` and `XxeRejectionTest` cover external entity and DTD rejection.

For HTTPS, `SafeHttpClient` in `openbank-libs-runtime` uses JVM certificate chain validation and hostname verification. Test-only trust anchors still pass through the platform PKIX trust manager; callers cannot supply a custom trust manager or TLS context.

Internal clients that retain an injected JDK `HttpClient` (the LLM gateway, content guard, embeddings, flagd and OPA sidecar) use `BoundedBodyHandlers.ofString()` instead of unbounded `BodyHandlers.ofString()`. The default response cap is 4 MiB; exceeding it cancels the response subscription and fails the call with `IOException`. Use `SafeHttpClient` for external egress, where the response cap and destination-host policy are enforced together.

### HTTP response lifecycle

Service clients reach in-cluster OpenBao over TLS on port 8203 (`https://openbao.vault.svc:8203`), and `EgressPolicy` entries for it use the default `https` scheme. The server still keeps its plaintext listener for the remaining secret-sync and rotation paths until that listener is retired.

The internal HTTP adapters and OpenBao transport bound the complete response body by the configured request deadline. A shorter request or transport deadline wins; the response-size limits remain unchanged. Expiry or thread interruption requests cancellation of the original JDK exchange.

The suspending OPA and LLM adapters also propagate caller coroutine cancellation to the blocking exchange. Cancellation propagates to the caller instead of becoming a policy outage or a fallback value. This uses the existing coroutine IO dispatcher; no separate executor or timer pool is created. Ordinary transport failures retain each adapter's existing error policy.

## Day-close participation (ADR-0342)

`com.openbank.libs.close` (in `openbank-libs-runtime`) is the participant side of the ledger's day-close contract: `CloseParticipationAssembler` folds a service's persisted job runs into one report per accounting day, and `CloseParticipationReporter` delivers it without ever failing the calling job. A job run that was refused or partially failed folds to `REFUSED`, which the ledger treats as NOT complete. In enforce mode the day stays in `CUTOFF` until a successful report or an attributable, justified waiver; shadow records the gap without holding close. A waiver never qualifies monthly readiness. Business dates must come from `AccountingClock`, never from the UTC `Clock` bean.

`exercisedJobs` identifies successful persisted jobs with observed work; an empty sweep does not exercise a monthly cycle. `sourceRunId` hashes stable source receipts, so retrying unchanged evidence does not advance the ledger's work watermark. Use `incomplete` to revoke an earlier positive report when due work is missing, even if no new journal exists. `reportingFrom` includes the preceding calendar month and preserves a longer recovery window. Never invent historical receipts to fill a proof.

The original five-argument report constructor and `copy`, including Kotlin default bridges, remain available to compiled consumers. Copying through the legacy entry point preserves the new source evidence. Generate ABI declarations with `updateKotlinAbi`, then run `checkKotlinAbi` in a separate Gradle invocation. Keep shadow and deployment holds until a complete representative live month and rollout review; SDK delivery alone does not authorize enforcement.

## Blob store opt-in and warm-up entity skipping (2026-10-17)

`PostgresBlobStore` is opt-in. It is enabled only when `openbank.objectstore.backend=postgres` is set; when the property is missing, the store is not enabled. `openbank-document-service` sets it explicitly (default `postgres`), and `openbank-customer-edge` sets it explicitly to `s3`.

The Hibernate Reactive warm-up (`HibernateReactiveWarmup`) skips entities whose owning bean was removed at build time, such as `ObjectStoreBlobEntity` when `PostgresBlobStore` is absent. Such entities are counted as inactive and are not queried, so the warm-up does not touch tables that the service does not own.

Resource-type warm-up expands each endpoint type into its nested types (container content, map keys and generic bindings, recursively) before building serializers, so a DTO reached only through a type variable such as `Page<List<Dto>>` is warm before readiness rather than on the first request (#12042). Opaque leaves such as `String` and primitives are skipped.

The raw-socket `SafeHttpClient` also enforces its whole-call deadline while sending a request body. One shared daemon closes expired sockets; successful and failed calls immediately remove their pending deadline tasks. Forced expiry disables `SO_LINGER` waiting so it cannot delay other calls’ deadline tasks. Normal completion preserves the socket configuration.

### OPA exchange phase diagnostics

Opt-in policy-exchange diagnostics correlate request construction, response arrival,
body parsing and completion using elapsed microseconds from a monotonic clock.
Failed response parsing records a failure phase and propagates the original error;
policy decisions, the configured exchange deadline and fail-closed behavior are unchanged.
Treat phase timings as diagnostic evidence: a timeout alone does not identify OPA
execution as its cause, and these measurements do not certify workload capacity.

## Fail-closed input and maintenance results

- A fee-waiver condition is evaluated only when its threshold is plain decimal
  digits, optionally with well formed thousands grouping. A decimal comma, an
  exponent, an out-of-range value, or further text after a segment or currency
  value makes it unparseable, so the fee is not waived.
- Partition maintenance does not treat a failed default-partition row count as
  zero rows: the pass fails, the caller logs it and records no success.

## Native staff approval (#20857, ADR-0223 D4)

The seventeen commands listed in `NativeFourEyes.actions` across thirteen services require
a positive policy decision even during the advisory phase. By default
`AUTHZ_FOUR_EYES_NATIVE=true` requires a verified staff person and strong authentication
for the maker and an independent checker. The separate `AUTHZ_FOUR_EYES_ENFORCE` rollout
still controls the other PDP obligations. The signed, service-specific automation paths
retain only their exact verified client, action and policy grant. The typed account freeze
proposal and disposition retain their own independent checker to avoid a second queue.

Publish and verify the service-local store and review routes before upgrading the runtime.
A missing policy or store blocks execution. A parked request returns HTTP 202 with
`PENDING_APPROVAL` and `approvalId`. Only the original account and person may retry the
exact request with `X-Approval-Id` after approval. Rejection, stale evidence and a prior
execution cannot unlock the command. Do not copy review summaries or headers to logs.
The test-only library disables this rollout for tokenless service simulations. A Quarkus
approval profile must opt in explicitly and provide real actor and store fixtures.
