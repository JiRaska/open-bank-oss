# OpenBank — agent & contributor guide

A banking platform reference implementation: a Quarkus/Kotlin monorepo of ~34 `openbank-*`
microservices, a Next.js `openbank-admin-ui`, and a shared `openbank-libs`. Hexagonal
architecture per service (ADR-0002).

**Authoritative rules live in [`openbank-libs/governance/rules.yaml`](openbank-libs/governance/rules.yaml).**
This file is the human-readable summary; `rules.yaml` is what CI enforces — when they disagree,
`rules.yaml` wins. [`CONTRIBUTING.md`](CONTRIBUTING.md) is the long-form narrative.

## The non-negotiables

Before a change is "done", run the ship-checklist (`/ship-check` runs the same checks CI gates on,
ADR-0029):

1. **Open a PR.** No direct commits to `main`. Branch `<type>/<scope>-<summary>`; squash-merge via PR.
2. **Versioning is automatic, and needs BOTH axes.** release-please cuts a release only when the
   commit **type** releases (`feat`/`fix`/`perf`/`security`, or breaking) **and** it touches a file
   under `<service>/` outside that package's `exclude-paths` (today `src/test`, plus `e2e` for
   admin-ui). The commit message *is* the changelog. Neither axis alone is enough:
   - A hidden type (`refactor` `docs` `test` `build` `ci` `chore`) does not release at any path —
     unless it carries a breaking marker, which renders a ⚠ section and so releases a major. That
     is the lever when a PR doesn't change shipped code (`rules.yaml: release_scope_mismatch`).
   - The path axis is broader than `src/main`: `governance.yaml`, `Dockerfile`, `build.gradle.kts`
     and the lint baselines all count. There is no include/allow-list — only `exclude-paths`,
     matching **directories** only, so a single file cannot be excluded.

   Do **not** hand-edit `version.txt`, `CHANGELOG.md`, or `quarkus.application.version` (it derives
   from `version.txt`).
   A module is a released component **iff** it has a `version.txt` (registered in
   [`release-please-config.json`](release-please-config.json) + [`.release-please-manifest.json`](.release-please-manifest.json)).
3. **API change ⇒ `openapi.yaml` updated + contract test.** Two independent version axes (ADR-0048):
   the **release** version (`version.txt`) and the **API-contract** version
   (`openapi.yaml:info.version`, whose major == URL `/api/v{N}`). An API change classifies its own bump
   from the OpenAPI diff (`oasdiff`), never forced equal to the release version.
4. **DB change ⇒ Flyway migration + rollback note. Event change ⇒ schema versioned backward-compatibly.**
   **Config change ⇒ no duplicate YAML keys** in `application.yaml` — SmallRye/SnakeYAML keep only the
   *last* of a repeated mapping key and silently drop the rest (CI enforces this). The same trap
   reaches `.github/gates/gates.yaml` and every YAML a gate parses with `yaml.safe_load`, and there
   it is worse: **a guard that READS a document cannot be the thing that notices the document is
   malformed.** Two PRs added `budget_seconds` to the same five gates within an hour on 2026-09-05;
   `gate-observability-declarations` read the duplicate, saw a budget, called it declared and passed,
   while `yamllint` reddened `main` for the whole queue. `check-duplicate-yaml-keys.sh` now covers
   that path too.
5. **Test the new behavior.** Coverage is ratchet-only (never lower); money-path services aim higher.
6. **Derived data is never hand-edited.** Catalog, coverage, and the governance manifest are
   CI-generated — edit the source, not the artifact.
7. **Money-path services** (`rules.yaml: money_path_services`) need one human approval + a threat model
   (`docs/threat-models/<service>.md`, ADR-0030).

## Commit format

```
<type>(<scope>): <imperative summary>
```
`type` ∈ feat|fix|perf|refactor|docs|test|chore|build|ci|security. `scope` = service without the
`openbank-` prefix (e.g. `ledger`, `sepa-payment`) — **the scope selects the released component**.
Sign every commit: `git commit -s -S`. Full vocabulary in `rules.yaml: commits`.

## Issues — the actionable backlog (ADR-0052)

Issues track *what needs doing*; they don't duplicate ADRs (decisions) or release-please (changelog).
Open one for a **fleet sweep**, a **governance follow-up** (the actionable tail of an ADR), a **bug**,
or an **enhancement** — not for architectural decisions (→ `docs/adr`), questions (→ Discussions), or
security holes (→ private Security Advisories). Every PR links its issue (`Closes #<n>` / `Refs #<n>`).
Labels are code (`.github/labels.yml`, applied by the Label-sync workflow) — don't create them by hand.
Every issue carries **exactly one kind** label — `bug`, `enhancement`, `governance`, `sweep` or
`tech-debt` (`rules.yaml: issues.kinds`). This repo is user-owned, so GitHub's native issue types
are unavailable and a label is the only carrier; a template sets it, `gh issue create` does not,
so pass `--label <kind>` yourself. `issue-kind.yml` flags violations with `needs-kind`.

Autonomous work is WIP-limited across every prefix in
`rules.yaml: autonomous_agent_prs.agent_branch_prefixes`, up to `max_open_prs` open PRs. Read both
values from `rules.yaml` rather than from here: since 2026-10-14 the prefix list is deliberately
empty (owner decision), so no branch counts against the ceiling. When the list is non-empty, count
all open PRs under those prefixes before opening another, and at the limit tend or reuse existing
work unless the user explicitly directs the new PR.

## Build

```
./gradlew :<module>:build                          # one service
./gradlew detekt ktlintCheck koverVerify build     # the local gate before a PR
```
CI is path-scoped (only changed services build). The domain layer has **zero** framework imports.

**Gradle stops at the first failing task, so a green-looking task list is not a list that ran.** In
that one-liner `test` precedes `ktlintCheck`; a failing `test` means ktlint never executes, and a
`test` failure can be environmental (a second Gradle build on the same machine takes the port, and
the run dies with `QuarkusBindException`) — so a genuine lint violation reaches CI while the local
gate looked like it had merely flaked. Read which tasks actually appear in the output, and re-run
the cheap checks (`ktlintCheck detekt`, seconds) on their own after fixing a test failure.

- **The shared Gradle build cache is live infrastructure while any build runs on the machine —
  clearing it mid-build produces spurious `NoSuchFileException` task failures, not a clean slate.**
  `~/.gradle/caches/build-cache-1` is written to and read from concurrently by every Gradle process
  on the host; deleting it while another session's build is in flight races that build's own
  writes/reads and fails its tasks with a missing-file error that looks like a build system bug.
  Only clear it when nothing is building.
- **Never `pkill -f gradle-wrapper.jar` (or any pattern-based kill) on a shared machine.** This host
  runs multiple parallel agent sessions; a pattern match kills every Gradle daemon on the box,
  including builds you did not start. Kill only PIDs your own session launched.

## Skills

- `/ship-check` — authoritative pre-merge preflight; mirrors the CI gates.
- `/bump <service>` — raise `version.txt` + `openapi.yaml` info.version per change type.
- `/open-pr` — branch, PR from template, verify bump + changelog present.
- `/release <service>` — assemble release notes (release-please).

## Engineering notes (common pitfalls)

These are real, repeatable gotchas — worth knowing before they cost you a debugging session.

A bullet tagged `[XX-nn]` is the rule; the incident, measurements and reasoning behind it are under the
same tag in `docs/pitfalls/`. Read that entry before you dispute, change or work around a rule, or when
you are debugging its symptom. New lessons follow the same split: short rule here, evidence there.
Files: `KQ` [kotlin-quarkus](docs/pitfalls/kotlin-quarkus.md), `DK` [detekt](docs/pitfalls/detekt.md), `FW` [flyway](docs/pitfalls/flyway.md), `PT` [pact](docs/pitfalls/pact.md), `AZ` [authorization-and-ops](docs/pitfalls/authorization-and-ops.md), `GO` [gitops](docs/pitfalls/gitops.md), `UI` [admin-ui](docs/pitfalls/admin-ui.md), `MA` [parallel-work](docs/pitfalls/parallel-work.md), `SP` [shell-probes](docs/pitfalls/shell-probes.md), `AR` [adr-registry](docs/pitfalls/adr-registry.md), `GH` [gh-cli](docs/pitfalls/gh-cli.md), `AC` [api-contract](docs/pitfalls/api-contract.md).

### Kotlin / Quarkus

- **Always fast-jar, never uber-jar.** Service Dockerfiles use `-Dquarkus.package.jar.type=fast-jar`
  and COPY `quarkus-app/`; an uber-jar leaves `quarkus-app/` empty → crashlooping pod.
- **`@ConfigProperty` optional fields must be `Optional<String>`,** not `String`: a missing value fails boot with `SRCFG00040`. `defaultValue = ""` does NOT make it optional (`SRCFG00014`), nor does `key: ${VAR:}` in `application.yaml`, nor a lazy bean scope: every injection point is validated at STARTUP. A service that cannot boot reports its tests as SKIPPED, so read the skipped count, not only failures. Gate: `check-configproperty-supplied.py` (#5844). [KQ-02]
- **Kotlin JUnit5 + `runBlocking` silent drop.** `fun foo() = runBlocking { }` infers a non-`Unit`
  return type and JUnit5 ignores the method. Write `fun foo(): Unit = runBlocking { }` or use a
  coroutine test runner.
- **`openbank.outbox.dispatch-enabled` defaults to `false`.** Any service with an outbox entity must
  set it `true` in `application.yaml`, or events never dispatch (no error, `attempt_count` stays 0).
- **After changing an INTERFACE, an incremental `:test` is not evidence.** Gradle does not recompile the anonymous `object : X` stubs that no longer satisfy it, so local runs stay green and CI fails `compileTestKotlin`. Run `:<svc>:build --rerun-tasks` after any interface change. [KQ-05]
- **CDI wiring isn't validated by `ktlintCheck` + unit tests.** Add `:svc:quarkusBuild` to your
  pre-push gate; ArC/CDI failures only surface there.
- **Panache reactive `persist()` on an application-assigned `@Id` is INSERT-only; use `merge` for updates.** Otherwise every lifecycle transition fails with `duplicate key ... _pkey` at flush. Use `Panache.getSession().flatMap { it.merge(entity) }` (example: `SddMandateRepositoryImpl`). Unit tests that mock the repository cannot see it; only a real-DB IT can (ADR-0126 D3, #1521). [KQ-07]
- **"The log says it happened, but there is no row" is two different defects: an INSERT never attempted, or one attempted and lost.** Tell them apart from the pooled `<table>_seq` (`increment_by 50`), before enabling SQL logging: a JVM draws a block only for a `persist`, so compare `last_value` from `pg_sequences` with `min/max(id)`; burned blocks mean inserts were attempted and lost. Companion query: outbox rows whose aggregate id has no entity row (#4512). [KQ-08]
- **A `Panache.withTransaction`/`withSession` reactive repo can't be called from a bare
  `@QuarkusTest` thread** — `runBlocking { repo.save(...) }` throws `No current Vertx context found`.
  Only a real HTTP request carries a Vert.x context: drive the flow through the REST endpoint
  (RestAssured + `@TestSecurity`) and assert the row with a plain JDBC read. This is also the only
  way to prove transactional-outbox atomicity (status change + outbox row commit together) — a mocked
  repo can't. Pattern: `LendingOutboxWriteIT`, `ConsentRevocationOutboxIT`.
- **A non-nullable `@QueryParam`/`@HeaderParam` is a 500 when absent, and `requireNotNull` in the body is DEAD CODE.** Declare it nullable, then check: `@QueryParam("x") x: String?` + `requireNotNull(x) { "query parameter 'x' is required" }`, or use `@DefaultValue`. libs-runtime maps `IllegalArgumentException` to 400; never add a service-local mapper (#526). In a `suspend fun` the null flows into the body silently. Primitives get `0`, not null. An outbound REST-client `interface` is not affected. Gate: `check-nonnull-jaxrs-params.py` (`nonnull-jaxrs-param-ratchet`, #3104, #3624). [KQ-10]
- **Every multi-word entity property needs an explicit `@Column(name = "snake_case")`.** Without it `createdAt` resolves to `createdat` while the migration wrote `created_at`, and every query answers 500 (42703); single-word properties happen to work, which hides it. Only six services set `CamelCaseToUnderscoresNamingStrategy`. Mocked-repository tests and health probes cannot see it. Gate: `check-entity-column-names.py` (gate `entity-column-names`); it checks the convention on purpose, do not extend it to parse DDL. [KQ-11]
- **A NUL (U+0000) reaching a Postgres text column is a 500 (SQLState 22021), and in JSON it arrives ESCAPED as `\u0000`.** Check the DECODED value: scanning raw bytes finds nothing, and matching the escape as text false-positives on a doubly-escaped backslash. It also arrives in QUERY PARAMETERS, which a Jackson-only guard never sees. `NulByteGuards` in libs-runtime rejects it fleet-wide (#5913). `value too long` and constraint violations are different: not decidable fleet-wide. [KQ-12]
- **A Kotlin annotation binds to the NEXT declaration: a top-level function between `@Path` and its class steals the `@Path`.** It compiles, the bean exists, and every request answers 404. Put nothing between the annotation and its class. Ask the running app what it serves (`/q/openapi` on the management port); 404 = unregistered, 405 = wrong method, 401 = needs a token. Only a `@QuarkusTest` over real HTTP catches it, not a test that calls the resource class (`McpEndpointRoutingIT`, #3371). [KQ-13]
- **An `Error` thrown in a FIELD INITIALIZER fails bean construction, and then every injection point of that bean, including endpoints that never use it.** Native loading (`System.load`, JNI, `OrtEnvironment`) throws `Error`, not `Exception`: catch `Throwable`, and keep it behind a nullable field, never a direct `private val x = Native...()` initializer in an `@ApplicationScoped` class. The same holds for any bean whose construction can fail, native or not (#3376). [KQ-14]
- **`@ApplicationScoped` is LAZY: an `init {}` guard or warning does not run at boot,** only on first use, which may be never. Add `@Startup` (`io.quarkus.runtime.Startup`) to any bean whose `init` is a boot-time gate or a config-sanity warning (#1299). [KQ-15]
- **A plain (non-`suspend`) `@Scheduled` method carries NO Vert.x context.** `runBlocking { … }` around a reactive Panache call throws `HR000068` and the job silently does nothing. Make it a `suspend fun`; `VertxContextSupport.subscribeAndAwait` is not the fix (it throws on an event loop). Hard rule: `rules.yaml: scheduled_methods`, gate `check-no-runblocking-in-scheduled.py` (#2148, #2187). [KQ-16]
- **A test that calls a `@Scheduled` method directly cannot see that bug:** the call supplies the context the scheduler does not. Drive the REAL cron from a `@TestProfile` that re-enables the scheduler (often off in `%test`) and shrinks the cron expression; examples: `StandingOrderExecutionSweepIT`, `LedgerSchedulerVertxContextIT`, `CnbIngestionSchedulerVertxContextIT`. In that profile use literals: it loads in a different classloader, so a randomized companion value differs between scheduler and assertion. [KQ-17]
- **Reference data is not an `enum class` — no numbers in value names, no second copy in another
  module.** `UP_TO_30K`/`DAYS_7` turn a business threshold into a compiled identifier (party-service
  derives `HIGH_TURNOVER` from `OVER_500K`), and a vocabulary copied per service drifts: the AML risk
  scale exists as seven enums on three scales. Model it as data or reuse the owning type.
  `check-enum-reference-data.py` (gate `enum-reference-data-ratchet`) ratchets both shapes; today's
  estate is baselined against #13434–#13441.
- **A Kafka `group.id` / `auto.offset.reset` written as a YAML key never reaches the connector in the deployed path.** The dotted leaf key is registered with quotes, nothing errors, and the connector uses its default. Set it in a `<svc>-msg-override.yaml` ConfigMap (`override.properties` + `config_ordinal=500`; worked example: `openbank-transaction-service`). Do NOT just delete the YAML key: local dev and tests read it. Do NOT force `earliest` on an existing group as a tidy-up: it re-reads the topic, a mass replay on money-path channels. A `group.id` equal to `quarkus.application.name` only looks correct. Gate: `check-kafka-dotted-keys.py` (#686, #2945). [KQ-19]
- **A skipped/disabled/no-op outcome must not share a boolean with success; give it its own enum value** (`ACCEPTED | SKIPPED | FAILED`). Otherwise an off-by-default adapter reports as a working one: pushes were recorded `SENT` with no APNs credentials. Name the metric for what you can establish (`accepted`, never `delivered`), and alert on "skipping and accepting nothing", not only on an error rate. Grep: `enabled` defaulting to `false` next to `success = true` (ADR-0252 phase 0, #4348). [KQ-20]
- **Never default a "when did this happen" field to `Instant.EPOCH`, and never test it with `isNotNull()`,** which passes against 1970. Assert recency: `isBetween(before, now)`. Grep: `: Instant = Instant.EPOCH` (#3882). [KQ-21]
- **When you point an alert at an existing metric, re-derive its value at t=0 on a cold pod.** A sentinel default that suits a report becomes a defect once something ALERTS on it: a liveness age seeded from `Instant.EPOCH` read as decades and fired after every restart, and no `for:` helps because the condition persists. A comment in the rule saying how the gauge is seeded is not evidence (ADR-0237, #2239, #4208). [KQ-22]
- **Before changing a sentinel or default value, grep every assertion that mentions it and ask what each one discriminates.** A test that told failure from success only by the old magnitude (`age > FIFTY_YEARS_SECONDS`) stays green and tests nothing after the fix. It needs a different observable (here `openbank_workflow_success_recorded`, 0/1), not a retuned bound. [KQ-23]
- **Before calling a wrong-looking value a live defect, find out whether anything READS it.** Enumerate the interface's implementations, then grep the field name across `src/main`. A field nobody consumes is a latent trap, not corruption; that changes urgency, blast radius, and whether to fix the value or the wiring (#3883, #3907). [KQ-24]
- **Do not enumerate event payload keys by grepping quoted names: payloads are built two ways.** Hand-built maps spell the key (`"settledAt" to …`); a serialised data class (`writeValueAsString(DocumentGenerated(…))`) has no literal anywhere. Read the serialised TYPE or a real message; "no hits" is a fact about the probe (#3883). [KQ-25]
- **A consumer that rethrows does NOT dead-letter unless its channel configures it: SmallRye's default `failure-strategy` is `fail`, which STOPS the channel.** In the same change as the rethrow add all four: `failure-strategy`, an explicit per-service topic, the `KafkaTopic` CR (topics are not auto-created) and the KafkaUser Write ACL. Write the topic key NESTED; the dotted one-liner `dead-letter-queue.topic: x` is inert:
  ```yaml
  dead-letter-queue:
    topic: openbank.dlq.<service>.<channel>
  ```
  Never rely on the implicit topic name: it derives from the CHANNEL name, which repeats across services, so they share one DLQ (#5698, #5745, #5751, #5752). [KQ-26]
- **A comment must not assert current CONFIGURATION ("this channel has no DLQ"): it goes stale and nothing re-checks it.** Describe the mechanism the code controls ("the record is nacked; the configured `failure-strategy` decides what follows") and let `application.yaml` answer the value. [KQ-27]
- **A fuzz/DAST job list showing a service is NOT evidence the service was tested; read what each job did.** Harness failures and real findings look identical there: in one run, six of seven failures never sent a request. Known harness causes: a datasource `username:` that is a config EXPRESSION (`${POSTGRES_USER:openbank}`) taken verbatim, and a Temporal worker registered at `StartupEvent` (switch it off with `openbank.<service>.worker.enabled`; every registrar must have exactly that switch, gate `temporal-worker-switch-naming`). The `pentest` attestation (C7) is earned by this workflow, so an unfuzzable service blocks it. [KQ-28]
- **MicroProfile `ResponseExceptionMapper` never sees the outgoing request's headers, and a
  connect/timeout failure produces no response for it to map at all.** It only gets a chance once a
  response comes back, so conditioning a retry decision on a request property (e.g. an
  idempotency/retry header) has to happen earlier in the pipeline — pair a `ClientRequestFilter`
  (to stash the property) with a `ClientResponseFilter` (to read it back), and handle
  `ProcessingException` separately for the no-response case (ADR-0321, #11014).
- **Idempotency lookup-then-save is a race, not a guard.** Reserve the key atomically first (Redis `SET NX` or a Lua script), then save with a compare-and-set that never overwrites a DIFFERENT request fingerprint. Release the reservation only on failure, never after a committed success and never on a replay. A durable DB dedupe table must compare the fingerprint too, not just the key (#10922, #10948, #10958). [KQ-30]
- **A canonical form used for hashing/fingerprinting must be injective, or two different requests
  hash the same.** `key=value` pairs joined by `\n` collide whenever a value itself contains `\n` or
  `=` — the delimiter is ambiguous. Use a length-prefixed encoding, or RFC 8785 (JSON Canonicalization
  Scheme, which orders keys by UTF-16 code unit) instead of an ad hoc join (#11017, #10926).
- **`java.net.http.HttpClient` re-resolves DNS at connect time — checking a hostname's IP once and
  proceeding does not stop DNS rebinding.** A validated-then-cached IP is not what the client
  actually connects to; the JDK does its own resolution on every request. Pin the vetted IP into the
  request (e.g. via a custom `Authenticator`/socket factory or an explicit connect-to override), not
  just into a pre-flight check (#11021).
- **RESTEasy Reactive's `UriInfo.path` starts with a leading `/` — a prefix check written without
  it silently never matches.** `path.startsWith("api/v1/...")` against an actual path of
  `/api/v1/...` is always false, so a filter gated on that check never runs, and nothing errors: the
  request just skips the gate. A mock-based unit test that stubs `UriInfo` cannot see this — only a
  real-HTTP `@QuarkusTest` reproduces the actual path shape. Two eIDAS/QSEAL/deprecation filters in
  psd2 shipped this way (#10997, fixed by #11008; advisory gate added in #11030).
- **OpenBao/Vault Transit `rewrap` has no documented `associated_data` parameter, and an unknown
  field is silently ignored (with a warning), not rejected.** Passing AAD to `rewrap` the way you
  would to `encrypt`/`decrypt` looks like it works — the call succeeds — but proves nothing about
  whether the ciphertext is actually bound to that context. Verify AAD binding against a real
  OpenBao/Vault container (attempt a rewrap with mismatched AAD and confirm it fails), never against
  a stub that just echoes success (#11038).

### ktlint
- Path-scoped CI only lints changed files, so a pre-existing wildcard import or a latent
  `function-signature` violation surfaces the first time you touch an older file. Let `ktlintFormat`
  collapse multi-line signatures; expand wildcard imports rather than hand-wrapping.

### detekt
- **`MagicNumber` fires on the percentile triple `publishPercentiles(0.5, 0.95, 0.99)`: call the shared `standardPercentiles()` instead.** It is an extension on `Timer.Builder`/`DistributionSummary.Builder` in `com.openbank.libs.observability.Percentiles` (openbank-libs-runtime, #10932). Do not redeclare `private const val P50/P95/P99` and do not add a baseline waiver; delete such constants where you find them. [DK-01]
- **`LongParameterList` fires AT the threshold, not above it.** `config/detekt/detekt.yml` sets
  `constructorThreshold: 9`, so a 9-parameter constructor is reported — adding a metrics port to an
  8-param endpoint fails the gate. Use field injection
  (`@Inject lateinit var metrics: XMetricsPort`) as `LoanStageEventConsumer`, `VopRateLimitFilter`
  and `McpEndpoint` do.

### Flyway
- **An UNTRUSTED Postgres extension (`vector`, `postgis`, `postgres_fdw`, `plpython3u`) cannot be created by the role Flyway connects as: green on every laptop (superuser), crashloop in the cluster (CNPG role is not).** You need BOTH halves: a CNPG `Database` resource (`spec.extensions[]`) that creates it in the cluster, and `CREATE EXTENSION IF NOT EXISTS` in the migration for local dev. Trusted ones (`uuid-ossp`, `pgcrypto`, `pg_trgm`, `unaccent`) need only the migration. Gate: `check-untrusted-pg-extension.py` (`rules.yaml: postgres_extensions`). [FW-01]
- **Never change a migration after it has been applied to a live DB** — Flyway checksums the whole
  file (comments included), so any edit triggers a `checksum mismatch` startup failure.
- **Committing migrations does not run them: `migrate-at-start` defaults to FALSE.** The deployed database then has zero tables and no `flyway_schema_history`, writes answer 500 (42P01), and the pod is still Ready. Set the config key, or `QUARKUS_FLYWAY_MIGRATE_AT_START` in the service's own gitops manifest (psd2's deliberate shape). `migrate-at-start` also requires a literal `quarkus.datasource.jdbc.url` in the file, because Flyway migrates the DEFAULT (JDBC) datasource. Gate: `check-flyway-default-datasource.py`, both directions (#3080, #3350). [FW-03]
- **Two branches can claim the SAME migration version and git will never say so:** `V10__a.sql` and `V10__b.sql` are different files, the merge is clean, and the service refuses to boot (`Found more than one migration with version 10`). Renumber to the next free version, only while the migration has never been applied. The failure hides as SKIPPED `@QuarkusTest`s with 0 failures, so **after merging main into a branch, build and test the merged result and read the SKIPPED count, not just failures.** Expect the same collision in every shared namespace: enum and `@Id` values, JSON/YAML map keys, and constructor/`lateinit` shapes of classes that tests instantiate by hand. [FW-04]

### Contract tests (Pact)
- **One BROKER-sourced `@Provider` test per provider.** Two `@PactBroker` classes for the same `@Provider` collide, since each fetches every pact; use one that picks the target per interaction in `@BeforeEach`. The sanctioned pair is a `@PactFolder` class (always runs) plus one `@PactBroker` + `@EnabledIfSystemProperty(pactbroker.url)` class (main-push only), as in `openbank-ledger-service`. Never have only the broker class; the next bullet says why. [PT-01]
- **A consumer pact alone CANNOT catch a wrong request path; only the provider replay can,** because the Pact mock server answers whatever path the client asks for. Never add a consumer pact without wiring or confirming the provider's `@PactFolder` replay, and confirm it runs on a PR. A `@PactBroker` class does not count: `PACT_BROKER_URL` is blank off main-push (ADR-0056), so it replays only after the merge. Gate: `check-pact-provider-replay.py`; a class that is broker-sourced, gated or excluded by its `build.gradle.kts` is not coverage. `KNOWN_UNCOVERED` there is empty; an entry needs a reason (#2269, #2283, #2327, #2338). [PT-02]
- **A deployed provider can be verified with LATER test code only when its production inputs are
  provably identical.** `verify-provider.yml` with `provider_version=P ref=F` checks out P and
  replaces `<svc>/src/test` (only) with F's, and only if `pact-version-tree-equivalent.sh
  --own-test-overlay` proves P and F byte-identical in everything else that builds the service —
  the rest of `<svc>/` including `version.txt`, every `openbank-libs*` `src/main`, `build-logic`,
  `gradle/` and the root build files. Anything else refuses; widening that set needs its own
  argument, not a convenient exception (#11597).
- **A test excluded from CI is a place where two artefacts drift with nothing to notice.** Swift's consumer test and its committed pact disagreed for exactly that reason, and the stated reason for the exclusion was false (#2319). Before honouring any "this test can't run in CI" comment, reproduce it. [PT-04]
- **In a consumer test the expected path must be a LITERAL; only the outgoing request may be reflected off the client's `@Path`.** Deriving both sides from the annotation is vacuous: they move together, so the test stays green when the client points at a route that does not exist (#2290). Do not copy `ProductCatalogPactConsumerTest`, which still has the symmetric shape (#2283, #2328). [PT-05]
- **Read the pact verdict from the JUnit XML, not the console.** pact-jvm prints
  `Not all of the N were verified` even on a fully green run — it is an artifact, not a failure.
  (`./gradlew … | tail` also masks the exit code; see the Kotlin block-comment note.)
- **`grep`ping `src/test` for the word "contract" does not find contract tests.** The prod-readiness
  C3 scorer did exactly that and scored pid, psd2 and sanctions as Verified on comment lines like
  `// the mark-and-sweep reconciliation contract`, while ap2 flipped Declared→Verified the moment an
  unrelated PR added a comment containing the word. Detect the artifact — an `au.com.dius.pact`
  import, or the `*Pact*Test.kt` / `*ContractTest.kt` naming — never the prose (#2291).
- **Never keep a gate's SCOPE as a hand-kept list of the things it checks: a short list reads as *passing*, never as *unchecked*.** Enumerate the artifacts, and make the exclusions the thing a human has to justify. Worked example: `pact-drift-check.yml` missed modules absent from its list, so the scope is now derived from the `@Pact(consumer = .., provider = ..)` annotations by `.github/scripts/derive-pact-drift-scope.sh`, which also fails on orphan pacts, uncommitted pacts and undeclared exclusions (#2284). [PT-08]

### OPA / authorization
- **Never put `@DefaultBean` on a security producer (e.g. a `PolicyDecisionPoint`):** a second producer in a service's `src/main` then silently WINS over it, which is a fail-open displacement. Two producers must fail `quarkusBuild` as an ambiguous dependency so a human decides. Use plain `@Produces` behind an opt-in `@IfBuildProperty` (#10952). [AZ-01]
- **`input.principal.type == "SERVICE"` can never fire; don't write it.** `AuthorizeInterceptor` emits only `ANONYMOUS`/`AI_AGENT`/`HUMAN`; M2M callers (Keycloak client_credentials) arrive as `HUMAN`, and no realm client is ever granted `ROLE_SERVICE`. Such a rule silently denies its intended caller once `AUTHZ_ENFORCE` is `true`. Identify an M2M caller by `input.principal.id` (`service-account-<clientId>`). `HUMAN` + `ROLE_OPERATOR` is NOT equivalent: real staff carry it too, so it over-grants. Gate: `check-no-service-principal-type.sh` (`rules.yaml: authz_policy`, ADR-0034, #266). [AZ-02]
- **A line added to `rules.yaml: authz.role_action_matrix` is a grant to a MACHINE, and no policy can veto it.** `rest.rego`'s `matrix-allows` permits any HUMAN with that role, and service-accounts are classified HUMAN and hold `ROLE_OPERATOR` in at least one realm. Neither `shared_m2m_write_prohibition` (keyed by reason name; never list `matrix-allows` there) nor a per-service `*_rest_ext.rego` can stop it. Declare every write action in `rules.yaml: shared_m2m_matrix_write_grants.declared`; gate `check-matrix-write-grants.py`. **Measure a policy claim with `opa eval` against the bundle ConfigMap**, not by reading rego: materialise it to the sidecar's layout (`rules-data.yaml` as `rules/data.yaml`), probe `data.openbank.rest.allow` per (principal, action), with a must-DENY and a must-ALLOW control in every run. A key OPA reads must be top-level in `rules.yaml`; check that it reached the derived `rules-opa-data.yaml` (#3734, #3765). [AZ-03]
- **The three realm JSONs in this tree disagree about which roles the M2M accounts hold** — the
  deployed gitops template and the docker realm give `service-account-openbank-services` only
  `ROLE_API`, while the CI realm gives it `ROLE_OPERATOR` and `ROLE_COMPLIANCE` and no `ROLE_API`.
  Any statement of the form "the shared client carries ROLE_OPERATOR" is environment-specific; take
  the union when reasoning about exposure, and say which realm you read. Read the roles with `jq`
  rather than from this bullet: an earlier wording put the docker realm on the wrong side.

- **Verify a backup by listing the objects (`aws s3 ls <destinationPath>`), never by reading a condition.** With no `barmanObjectStore` configured, CNPG's archiver is a no-op that reports success: `ContinuousArchiving=True` and `pg_stat_archiver` both look healthy with zero objects stored. `cnpg-backup-declared-gate` covers databases that never declared a destination; its enforced sibling cannot see them. [AZ-05]
- **WAL archiving is not a backup, and the cluster looks green in between.** A recovery point needs
  a BASE backup plus WAL; with archiving freshly working and no base backup,
  `ContinuousArchiving=True` while `firstRecoverabilityPoint` is empty — restoring is impossible and
  the only field that says so is one nobody alerts on. After enabling backup on a cluster, force the
  first base backup (an unmanaged `kind: Backup`) instead of waiting for the ScheduledBackup, and
  assert `status.firstRecoverabilityPoint` is set.
- **EKS Pod Identity credentials are injected at ADMISSION: a new association does nothing for a pod that is already running.** WAL archiving keeps failing with `Unable to locate credentials` until the pod is deleted and re-admitted. For a single-instance CNPG cluster budget about 4 minutes of downtime for that restart, not 30 seconds (`terminationGracePeriodSeconds` is 1800 and the smart shutdown waits). Different case: an existing association missed during a node roll (#1759). [AZ-07]

### GitOps / Kubernetes / OPA policy bundles
Full pitfalls — node livelock, `optional: true` secret refs, Argo Rollout dead-`stable` deadlock,
Kyverno admission-vs-runtime, `cosign attest` being additive — live in
[`openbank-infra/CLAUDE.md`](openbank-infra/CLAUDE.md); they load when you touch that tree. Two
fire from *outside* it, so they stay here:
- **Editing any `.rego`, or a `rules.yaml` key the policy READS (`data.rules.<key>`), restamps every service's OPA bundle + pod-roll annotation.** Regenerate the derived files FIRST, then every bundle, and commit the lot:
  ```
  python3 .github/scripts/gen-rules-opa-data.py
  python3 .github/scripts/gen-agents-opa-data.py     # needs `opa` on PATH
  find openbank-infra/gitops/components -name 'gen-*opa-bundle*.sh' | sort | xargs -n1 bash
  ```
  Never hand-edit a bundle or an annotation. Bundles embed only the derived subsets `rules-opa-data.yaml` and `agents-opa-data.yaml`, so other `rules.yaml` keys, and charter fields other than `id`, `skills`, `tools.allow` and `tools.deny`, restamp nothing (`agents.yaml: tool_tiers` IS read: regenerate after editing it). A policy that reads a new `data.rules.<newkey>` needs no list edit, only regeneration. Such a PR has a short shelf life: merge with `--auto` (not `--admin`), or a competing governance PR conflicts it (#3357, #3927). [GO-01]
- **Never hand-roll `trivy` + `cosign attest`/`verify` in a workflow** — source
  `openbank-infra/scripts/lib/cosign-attest.sh`. It passes `--platform` (remote scans default to
  amd64 and silently miss an arm64-only image) and checks the SBOM *before* attesting; `cosign
  attest` is additive, so a green `verify-attestation` can be about an earlier build's envelope.
- **Verify realm-template changes against a local Keycloak BEFORE the PR — import runs on cold
  start only, so a broken template ships silently.** The realm-JSON shapes are version-specific
  traps: authorization policies want `config` maps (not first-class fields), a scope permission is
  `type: "scope"` (not `scope-permission`), the `token-exchange` authorization scope must be
  declared before a permission references it, the requesting client needs
  `standard.token.exchange.enabled=true`, and client descriptions cap at 255 chars (a longer one
  fails the whole import). Recipe: substitute the `__PLACEHOLDER__`s, then
  `docker run -v <file>:/opt/keycloak/data/import/realm.json quay.io/keycloak/keycloak:<version>
  start-dev --import-realm` and exercise the flow end-to-end (mint + exchange + inspect the JWT).
  Also: a test user needs `firstName`/`lastName`/`email` or KC 26's user profile answers
  "Account is not fully set up" with no hint why.

### admin-ui
- **Run vitest via `npm test`, never bare `npx vitest run`.** The `pretest` hook bakes the
  CI-generated artifacts (`governance.json`, `catalog.json`); without them the governance/finops
  taxonomy and registry-guard suites fail on an "empty manifest" that reads exactly like a
  main-branch regression but is only a missing artifact. Full green = pretest + suite, not the
  suite alone.
- **Quote mermaid node labels that contain `@`, and write a literal `;` in a `sequenceDiagram` message or `Note` as `#59;`.** Both are syntax errors that render as a red "Mermaid render failed" box in Service Docs, and the caret points at unrelated earlier text. Gate: `mermaid-parses`. The `@` trap is version-bound (Mermaid 11 rejects it, 12.3 accepts it inside a bracketed label), so never use it as a negative fixture: use forms the installed parser still rejects (`a@{ shape: nope }`, a literal `;`). When you bump mermaid, run every mermaid self-test (#15330). [UI-02]

### Multi-agent / parallel work
- **A review fix pushed to a PR branch AFTER auto-merge fires is silently lost: the squash already happened and the push does not error.** Check `gh pr view --json state` before pushing a fix; if the PR already merged, cherry-pick the lost commit into a new PR (#10927, #10990). [MA-01]
- **Commit and push early — a `/private/tmp` worktree can vanish mid-edit.** Several agent
  sessions share this machine and a worktree directory is one `worktree remove`/cleanup away from
  gone; the branch ref survives, your uncommitted diff does not. Stage in small commits and push
  the branch before the PR exists.
- **Stacked PRs: merge the ADR/parent branch INTO the child instead of waiting.** When a child PR
  references files living only in an unmerged parent PR (e.g. ADR numbers the registry gate
  requires on-branch), merging the parent branch into the child makes the child's CI green
  independently; the shared files drop out of the diff as the parent lands on main.
- **`merge-priority:expedite` is the OWNER's lever — an agent never applies or removes it.** The merge
  train serves a labelled, armed PR first in its lane (after a fix for a red main). Agents run under the
  owner's token, so nothing technical stops an agent labelling its own PR; that is exactly why the rule
  is absolute. To get a PR expedited, say so in the report and let the owner label it.
- **A PR-queue drain has a CEILING, and "queue empty" is the wrong success measure.** Parallel agents open PRs faster than you merge them, and what remains (money-path scopes, `governance(...)`/`security(...)` types, auth changes, new services) needs a human by rule, or is someone's live worktree. Stop when nothing SAFELY mergeable remains, and say what is left and why. [MA-05]
- **A green PR can still be the wrong one to merge — classify by category before reading checks.**
  #3009 had all five required contexts green and duplicated a guard merged an hour earlier
  (#2984): same inputs, same comparison, same cited defect. Merging it would have put two copies
  of one rule in `Validate manifests`, on every PR, to drift apart later. CI cannot see that;
  only looking at what else landed recently can.
- **Parallel agents land on the SAME artifact routinely: ask "what else touched this file today" as well as "are the checks green".** CI cannot see it. Compare CONTENT: `git diff origin/main origin/<branch> -- <file>`, or a shasum of both sides. Then decide: identical (the merge is a no-op), a true duplicate (close one), or genuine divergence (an authoring decision). `gh pr view --json files` is computed against the MERGE-BASE, so it still lists an overlap whose content already agrees (#2984, #3009, #3024, #3079, #3103). [MA-07]
- **`git checkout <ref> -- <file>` is a WHOLE-FILE take, and it reads in the diff like an ordinary conflict resolution.** It has silently dropped the very feature a branch existed for. Prefer a union merge when both sides changed the file; where a whole-file take is right (`main` carries an equivalent implementation), say so in the commit message. After resolving ANY merge, run the WHOLE module suite, not the tests you touched. Deliberately NOT a gate (it fired 577 times on correct PRs); after bulk conflict resolution run it as a one-off audit: list files whose merged blob equals `main`'s although the branch had changed them (#9685). [MA-08]
- **A merge git calls CLEAN can still DELETE content:** when two sides add neighbouring entries to the same list, git may keep only one, with no conflict and exit 0. After any merge, diff the RESULT against what you merged into (`git diff --name-only origin/main`), and for a structured file count the entries before and after. Most exposed: `.release-please-manifest.json` (must stay in lockstep with `version.txt` and `release-please-config.json`, ADR-0029), `gates.yaml`, `rules.yaml` lists, `event-contract-baseline.txt` (#3007, #3241). [MA-09]
- **A UNION conflict resolution is wrong the moment the other side EDITED your text rather than appending next to it.** It yields spliced paragraphs, two `companion object` blocks, or a duplicated YAML key that parses and silently drops everything but the last. Union REMOVALS freely; union ADDITIONS only after checking that the other side did not edit the same lines. Then run `git diff origin/main --name-only` and open every file whose presence you cannot explain. [MA-10]
- **Re-run a diff-scoped gate AFTER the commit: its subject is the commit, not the working tree.** A file reverted to `main`'s content leaves the changed set, so its paired change is suddenly unaccompanied and CI fails what passed locally. Applies to every gate keyed on "changed files" (e.g. `check-threat-model-diff.py --base origin/main`). [MA-11]
- **An advisory gate prints its finding and exits 0, so `echo $?` reads clean on a real defect.** For any advisory gate (e.g. `check-duplicate-yaml-keys.sh`, `ADVISORY mode`), grep the OUTPUT for findings. [MA-12]
- **A finding from a CI run goes stale in MINUTES while a parallel agent is active.** Diff the file at the CURRENT head, not the head the run used, before you report or fix it. [MA-13]
- **Before `/bump`, `git fetch` and read `version.txt` and the release manifest AS OF `origin/main`, never from your branch's base.** A bump computed on a stale base can claim a version release-please already shipped, and the version-sync gate does not notice: it checks `version.txt == package.json`, not "is this number still free". A shallow worktree's `origin/main` does not move on its own (#3721, #3753). [MA-14]
- **Omitting `--delete-branch` does NOT protect someone else's worktree — the repo sets
  `delete_branch_on_merge: true`.** That setting deletes the remote ref regardless of the merge
  flag, so the precaution is theatre. The local branch and working tree survive (verified on
  #2960), so nothing is lost, but if the branch had unpushed commits their only off-machine copy
  would be gone. Check the repo setting before promising the protection, not after.
- **A GitHub-hosted job wedged at RUN level reads as "queued" forever: cancel the run and retrigger.** Diagnose in this order: `gh run list --branch <b>` (RUN queued means no job started), the jobs' `labels` (`ubuntu-latest` means the self-hosted pool is irrelevant), then repo-wide `actions/runs?status=in_progress`. **A push whose delivery GitHub dropped never acquires runs retroactively** (`total_count: 0` for that `head_sha`): retrigger or push again instead of waiting. [MA-16]

**The tree-scoped detail lives in [`.github/CLAUDE.md`](.github/CLAUDE.md)** — workflow
mechanics, gate declaration, log-reading, bot signing, runner isolation. It loads when you
touch `.github/`. What stays here is what fires from OUTSIDE that tree: editing
`rules.yaml`, an `application.yaml`, or merging a PR from anywhere.

### Shell probes
- **A probe fails by reporting CLEAN: source `.github/scripts/lib/probe.sh` instead of re-deriving one.** BSD tools take GNU-ish input, do not error, and return a plausible nothing. Use `probe_utc_epoch` (BSD `date -j -f` ignores the trailing `Z`), `probe_files_modified_since` (`-newermt "-60 minutes"` is always empty on BSD), `probe_remote_branch_exists` (`git rev-parse origin/<b>` reads the local tracking ref), `probe_pr_failing_checks` (job names contain spaces, so `awk` columns shift), `probe_lint_findings` (a newline-joined file list arrives as ONE argument; never post-filter a linter's output, it hides failures that are not findings), `probe_commit_touches_path`, `probe_zombie_runs`. Each is held to a known-positive and a known-negative by the gate `probe-lib-known-positive`: `bash .github/scripts/lib/probe.sh --selftest`. [SP-01]
- **`git show <sha> -- <path>` exits 0 and prints NOTHING for "unchanged", for a misspelled path, and for a root-relative path used from a subdirectory.** Pathspecs resolve against `$PWD`, while `git status` / `--name-only` print root-relative paths. Use `probe_commit_touches_path <sha> <repo-root-path>`: exit 1 = it does not touch it, exit 2 = no such file. The `:/` prefix alone fixes only the directory problem, not a misspelling (#9736). [SP-02]
- **`status=in_progress` is not a measure of CI load: 189 of those runs are wedged** (all jobs `completed`, run never transitioned) and not reapable: `cancel` and `force-cancel` both answer HTTP 500. Subtract them with `probe_zombie_runs` before any statement about saturation. [SP-03]

### Reviewing a diff
- **Use 3-dot diff for pre-merge review:** `git diff origin/main...origin/<branch>` is the actual
  squash delta; 2-dot includes main's post-divergence commits and makes stale branches look like
  regressions.

### ADR registry
- **When a gate fails on a PR whose diff cannot plausibly reach it, run that gate against bare `origin/main` first.** A stale derived ADR file on `main` reddens EVERY open PR through the enforced `check-adr-registry.sh`, and shows up twice: in the `gates (registry-kotlin-data)` shard and in `Validate manifests` (#9711, #9720). [AR-01]
- **For every derived file: regenerate, then stage and COMMIT, then run the check; never regen, check, commit.** A failing check restores the derived files to HEAD on exit, so you would commit the restored content. Applies to `gen-index.sh` / `check-adr-registry.sh` (`README.md`, `DIGEST.md`, `CURRENT.md`, `index.json`; #3983) and to `check-eu-ai-act.sh` (`docs/compliance/eu-ai-act.md`; #4002). [AR-02]
- **`git mv` + a follow-up edit = a PURE RENAME commit — the edit stays unstaged.** When
  renumbering an ADR after a number collision with main, `git mv` the file, edit the H1, `git add`
  the file AGAIN, then commit — or the registry gate fails with "H1 says number N but filename is
  M" on a file that looks correct in your working tree (#3983).
- **An `agents.yaml` change has THREE derived tails; regenerate all of them or enforced gates fail on main:** `docs/compliance/eu-ai-act.md` (`gen-eu-ai-act.py`), the OPA bundle ConfigMaps + pod-roll `policy-checksum` annotations (every `gen-*opa-bundle*.sh` under `openbank-infra/gitops/components`), and `openbank-admin-ui/ai-governance-snapshot.json` (`gen-ai-governance-snapshot.py`; also stale after a `prompts/registry.yaml` change). Template: #4002 (#3771). [AR-04]
- **Don't regenerate by hand: run `bash .github/scripts/regen-derived.sh`.** It runs every generator in dependency order for the sources your branch changed; `--all` runs the lot. It deliberately runs no checker, so commit first, then check. The `regen-derived-inventory` gate keeps its generator list complete. [AR-05]

### gh CLI
- **ALWAYS write a PR/issue body to a file and pass `--body-file`; never `--body` with an inline string,** even when you think it has no backticks: zsh executes backticks in a double-quoted string and silently drops the text (#2890, #2919). Same for `--comment` and `gh release create --notes`; with `gh api`, never `-f body=` but `-F body=@file`. If you did use `--body`, re-read the published text (`gh pr view <n> --json body`) and grep it for `()` and for the phrases you meant to include.
  **With `--body-file` GitHub does NOT apply `.github/PULL_REQUEST_TEMPLATE.md`, so append its `## Security checklist` section to the body yourself:** the enforced `security-checklist-money-path` gate requires it on any PR touching a money-path service. If it is missing, edit the description and re-run the gate; it reads the LIVE body, no empty commit needed (#8757, #8940). [GH-01]
- **`gh` needs a repo context: outside a checkout it fails with `failed to run git: fatal: not
  a git repository`,** which reads like a content or permissions problem rather than a cwd one.
  Pass `-R <owner>/<repo>` explicitly in any script whose working directory is not guaranteed —
  and note a verification command failing this way returns *nothing*, which is easy to misread
  as "the thing I was checking is absent".
- **`--delete-branch` on a stacked parent CLOSES the child PR, and that is not reversible:** the child can be neither reopened nor retargeted, only rebuilt as a new PR, and the merge prints nothing about it. Check `gh pr list --base <branch>` first. Retarget each child to `main` BEFORE merging the parent, or merge without `--delete-branch` and clean up once the whole stack has landed (#3055, #3063, #3111). [GH-03]

### API contract (ADR-0048)
- **Two racing spec PRs can both claim the same `info.version`; whoever lands second takes the next one.** After any competing `openapi.yaml` change merges, and after resolving a conflict against `main`, re-check `info.version` against the CURRENT `main` and re-bump. A version line that merges "cleanly" is the trap. The gate resolves the merge-base at run time (#534), so what it cannot see is a competing merge after your last CI run: a branch that has been sitting is the risk (#481, #524). [AC-01]
- **`oasdiff` compares a spec to its own PREVIOUS version, never to the implementation, so a spec enum that was wrong from the first commit stays wrong with every gate green.** Compare spec enums and DTOs with the Kotlin domain; gate `check-openapi-enum-vs-domain.py` (gate `openapi-enum-domain-drift`). Correcting one is *breaking* to `oasdiff` but takes the `correction` class in `check-api-contract.py`: MINOR, no URL major. That applies only while the PR touches nothing else in that service, so **put the drift test outside the service directory**. A downstream spec that republishes the vocabulary is evidence of which side is canonical (#5895, #5962). [AC-02]
- **The number can also be taken by an ALREADY-MERGED PR, which a scan of open PRs does not show.** Read the version off live `main`, and again after every rebase: `git fetch origin main && git show origin/main:<svc>/src/main/resources/openapi.yaml | grep -m1 '^  version:'`. In a stack each PR takes the next number in order; point a child's PR base at the parent branch, or the gate sees a multi-minor jump (#3037, #3055). [AC-03]

## Capturing what we learn

A corrected non-obvious mistake or a hard-won lesson belongs **in the repo**, where every contributor
reads it. Route each by kind (authoritative spec: `rules.yaml: knowledge_capture`):
- **Operational footgun** → a one-line bullet in the matching section above, or the relevant
  `<service>/CLAUDE.md`: symptom + fix, imperative.
- **A hard, checkable rule** → encode it in `rules.yaml` and, where feasible, a CI guard, so it is
  *enforced* not merely documented. Summarize the human-readable form here.
- **A recurring workflow** → a skill under `.claude/skills/`.

Always act on the authoritative source on `origin/main` — not a local snapshot or cached page. The
repo is the single source of truth.

## Where things are

- Rules (authoritative): `openbank-libs/governance/rules.yaml`
- Architecture decisions: `docs/adr/` (governance is 0029/0030).
  - **Reading them: start at `docs/adr/DIGEST.md`, not at the ADRs.** It is the whole
    decision history as one line per ADR (~16k tokens vs ~400k for the fleet). Read it,
    then open only the ADRs it points you at. Grepping the fleet finds whichever ADR
    matched a keyword, not the one that decided the thing. `docs/adr/CURRENT.md` is the
    same lines with superseded/rejected ADRs dropped and the rest grouped by domain tag —
    read it for what the rules ARE, the digest for how they got that way.
  - **Writing one: `docs/adr/new.sh "Title"`.** Never hand-copy an existing ADR — the
    header is a validated YAML front-matter block (`docs/adr/SCHEMA.md`), with closed
    enums and a closed tag vocabulary (`docs/adr/tags.txt`), and `new.sh` also allocates
    a collision-free number. Fill in `tags` and `summary`; the scaffold's placeholders
    are rejected by CI on purpose.
  - Before pushing: `bash docs/adr/gen-index.sh && bash .github/scripts/check-adr-registry.sh`.
  - **In a PR, prefer NOT committing `README.md`/`DIGEST.md`/`CURRENT.md`/`index.json` at all.**
    The merge train regenerates them in every carrier, and `check-adr-registry.sh` accepts a PR
    that leaves them untouched (it reports the drift as a notice). Every ADR PR that commits its
    own copy conflicts with every other one on the same four files; on 2026-11-12 that alone
    needed hand-made merges on ten PRs. If you did commit them and they conflict, take main's
    side and regenerate — never hand-merge them.
    `README.md`, `DIGEST.md`, `CURRENT.md` and `index.json` are DERIVED — never hand-edit them.
- Shared runtime plumbing (ADR-0122 domain/runtime split): pure domain logic —
  security, audit envelope, outbox ports, idempotency store — lives in
  `openbank-libs-domain/src/main/kotlin/com/openbank/libs/`; framework-touching
  code — `web/ServiceInfoResource`, audit publisher, outbox dispatchers,
  idempotency impl — lives in `openbank-libs-runtime/src/main/kotlin/com/openbank/libs/`.
- Per-service specifics: that service's own `CLAUDE.md`.
