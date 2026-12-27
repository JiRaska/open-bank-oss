# Kotlin / Quarkus pitfalls: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
Section references inside an entry ("the sibling bullet above") mean the root `CLAUDE.md`.

## KQ-02

- **`@ConfigProperty` optional fields must be `Optional<String>`,** not plain `String`, or a missing
  value throws `SRCFG00040` at boot. Use `Optional<String>` + `defaultValue`. **`defaultValue = ""`
  is NOT a way to make one optional** — measured 2026-08-21, SmallRye answers `SRCFG00014: required
  but it could not be found in any config source`, so an empty default leaves the property exactly
  as required as no default at all. Nor does bean scope help: validation happens once at STARTUP in
  `ConfigRecorder.validateConfigProperties`, over every injection point, so an `@ApplicationScoped`
  bean's laziness defers nothing and the service simply does not boot. This bullet had existed for
  months and audit-service shipped the shape anyway (#5844) — prose is not a control, so
  `check-configproperty-supplied.py` now enforces both halves, plus the sibling case where
  `application.yaml` DEFINES the value as empty (`key: ${VAR:}`), which no `defaultValue` rescues.
  Two things made #5844 cost days rather than minutes, and both generalise: a module CI never
  rebuilt stays red on `main` unseen, and **a service that cannot boot reports its tests as
  SKIPPED** — that module read `1 failed, 15 skipped` instead of 143 failures, and a skip count
  scans as a pass. Read the SKIPPED number, not just the failure count.

## KQ-05

- **After changing an INTERFACE, an incremental `:test` is not evidence — Gradle will not recompile
  the anonymous implementations that no longer satisfy it.** Adding one member to
  `CapitalizeInterestUseCase` broke both `object : CapitalizeInterestUseCase` stubs in
  `InterestWorkflowLivenessTest`, and **every local run stayed green**: the test file had not
  changed, so the incremental compiler left it alone and `:test` passed against a stale class file
  while the interface beneath it had grown an abstract member. CI builds clean and failed
  `compileTestKotlin` on the first try. Re-run `:<svc>:build --rerun-tasks` after any interface
  change — it is the only local invocation that reproduces what CI does, and it costs ~90 s. Same
  hazard as the constructor/`lateinit` note under Flyway ("the constructor or field shape of any
  class a test instantiates by hand"), reached from the other side: there the test changes and the
  class does not, here the interface changes and the test does not. Both are invisible until
  something compiles from scratch.

## KQ-07

- **Panache reactive `persist()` on an application-assigned `@Id` is INSERT-only — use `merge` for
  updates.** An aggregate whose `@Id` is set by the app (not `@GeneratedValue`) fails *every*
  lifecycle transition with `duplicate key value violates ... _pkey` at flush if the repo `save`
  calls `persist`/`persistAndFlush`: Hibernate schedules an INSERT and never an UPDATE, because a
  non-null assigned id can't distinguish transient from detached. Use
  `Panache.getSession().flatMap { it.merge(entity) }` (the upsert SDD's `SddMandateRepositoryImpl`
  already documents). Invisible to unit tests that mock the repository — consent-service shipped this
  way and every revoke/reject/activate 500'd, caught only by a real-DB IT (ADR-0126 D3, #1521).

## KQ-08

- **A missing row is TWO different defects, and the POOLED SEQUENCE tells them apart without any
  logging.** "The log says it happened and there is no row" is either an INSERT that was never
  attempted (an upstream branch returned early) or one that was attempted and lost (rolled back,
  or never reached the WAL) — opposite fixes, and no error line distinguishes them because neither
  path logs. Every table here carries a Hibernate `<table>_seq` with `increment_by 50`, and a JVM
  draws a block **only** when allocating an id for a `persist`, so the gaps in the surviving ids are
  a free record of how many inserts were attempted. On #4512 the ids either side of the missing
  window were 1351 and 1601 with exactly four blocks burned between them (1401/1451/1501/1551) —
  one per fan-out — which converts "no row" into "four inserts were attempted and lost" in a single
  `select last_value from pg_sequences` plus a `min/max(id)`. Read it *before* enabling SQL logging;
  it is retrospective (the sequence state survives long after logs and metrics age out) whereas
  `log_statement` only ever answers about the future. The companion query for the same class of
  defect is the orphan join — an outbox row whose aggregate id has no row in the entity table.

## KQ-10

- **A non-nullable `@QueryParam`/`@HeaderParam` is a 500, and `requireNotNull` in the body is DEAD
  CODE — the parameter must be declared nullable.** JAX-RS injects `null` for an absent parameter;
  Kotlin's null-safety is compile-time only, so the declared type only decides *where* the failure
  lands, and every landing is a 500 (`GenericExceptionMapper`). Measured with `javap`: a plain `fun`
  emits `Intrinsics.checkNotNullParameter` at **offset 0**, so a guard written in the body compiles
  to nothing — the NPE already threw. A **`suspend fun` emits no intrinsic at all**, so the null
  flows into the body and fails at the first dereference; where nothing dereferences it, the request
  proceeds with a null the signature promised could not exist, which is worse than the 500 and
  invisible. That is how three services shipped
  `require(idempotencyKey.isNotBlank()) { "Idempotency-Key header is required" }` that answered
  **500 for the absent header** — the exact case it was written for — and 400 only for a blank one.
  Write `@QueryParam("x") x: String?` + `requireNotNull(x) { "query parameter 'x' is required" }`;
  libs-runtime maps `IllegalArgumentException` to 400 (never add a service-local mapper, #526). The
  primitive case differs and is out of scope: JAX-RS supplies `0`, not null. `@DefaultValue` is the
  other correct answer where one exists. Enforced by `check-nonnull-jaxrs-params.py` (gate
  `nonnull-jaxrs-param-ratchet`) — money-path fixed, the tail baselined (#3104, #3624). Counting
  trap: an outbound REST-client **`interface`** carries the identical annotation and is NOT a defect
  (the caller supplies the argument, compile-time checked), which is half of every naive grep.

## KQ-11

- **An entity property with no explicit `@Column(name = ...)` asks for a column no migration here
  ever creates — and it is wrong for every MULTI-WORD property while right for every single-word
  one, so the class reads as internally consistent.** Hibernate's implicit name is the property
  name verbatim and Postgres folds an unquoted identifier to lower case, so `createdAt` resolves to
  `createdat` while the migration wrote `created_at`. Only six services set
  `physical-naming-strategy: CamelCaseToUnderscoresNamingStrategy`; in the other ~46 the name must
  be spelled out. consent-service's `SuppressionEntity` had six of ten columns wrong, and
  `GET /api/v1/suppressions/party/{partyId}` answered **500 on every call from the day it shipped**
  (`SQLGrammarException: column se1_0.createdat does not exist (42703)`). Nothing could see it: the
  unit tests mock the repository so no SQL is issued, health probes never touch the table so the pod
  stays Ready, and the two sibling entities in the same package DO name their columns — so the file
  next door looked like the convention was being followed. It took schemathesis fuzzing the running
  service to find it. `check-entity-column-names.py` enforces it (gate `entity-column-names`).
  Note what that gate must NOT do: deriving "does this column exist" from the DDL needs real parsing
  (partitioned tables, custom enum types, ALTER/RENAME chains) and two attempts produced 12 and then
  ~40 false findings against correct code — including all of sanctions-service, whose columns are
  named explicitly in the Kotlin use-site form `@field:Column(name = ...)` that a `@Column`-only
  regex cannot match. A gate that cries wolf about correct code is worth less than nothing, so it
  checks the convention, which is fully decidable.

## KQ-12

- **A NUL byte (U+0000) reaching Postgres is a 500, and it arrives ESCAPED — so a raw-byte scan of
  the request finds nothing and reports clean.** Postgres cannot store U+0000 in any `text`/`varchar`
  column (`invalid byte sequence for encoding "UTF8": 0x00`, SQLState 22021); Hibernate raises it at
  flush, far past every handler, so `GenericExceptionMapper` renders a well-formed `INTERNAL_ERROR`
  body — which is why "it did not crash" and "the response parsed" both pass against it. Rejected
  fleet-wide now by `libs-runtime`'s `NulByteGuards` (#5913), and two things about it generalise.
  First, the carrier: five services, **six** operations, and two of them carried the NUL in a QUERY
  PARAMETER, not a body — those requests have no entity at all, so a Jackson-only guard is
  structurally green about them. Enumerate the carriers from the fuzz artifacts before choosing where
  a guard goes. Second, the wire form: inside JSON the character is the six ASCII characters of a
  `\u0000` escape, legal JSON that Jackson decodes happily, so only the DECODED value answers the
  question — scanning the stream for byte `0x00` sees nothing, and scanning for the escape as text
  false-positives on a doubly-escaped backslash. Sibling of the `value too long` / duplicate-key
  cases in the same issue, which are deliberately NOT this: a length limit is per-column and a
  `ConstraintViolationException` is 409-or-400 depending on which constraint, so neither is decidable
  fleet-wide. U+0000 is, because no valid request can carry it and no column can accept it.

## KQ-13

- **A Kotlin annotation binds to the NEXT declaration — a top-level function between `@Path` and its
  class silently steals it.** `McpEndpoint` had `@Path("/mcp")`, then a top-level
  `private fun String?.sanitizeForLog()`, then `class McpEndpoint`. The `@Path` bound to the
  *function*; the class carried none, RESTEasy never registered the resource, and **every POST /mcp
  answered 404 on a running pod** for the whole life of the endpoint. Nothing else changed shape: it
  compiled, it was still a CDI bean, `McpEndpointIdentityTest` (which calls the class directly) stayed
  green, and its siblings `/agent/chat` and `/api/v1/proposals` served normally. Downstream, admin-ui
  maps any error to "not deployed", so a healthy service rendered as *"Agent-service (MCP) is not
  deployed in this environment"*. **Ask the running app what it serves** — `/q/openapi` on the
  management port lists the registered paths, and 404-vs-405-vs-401 discriminates "unregistered" from
  "wrong method" / "needs a token". A unit test that calls a resource class cannot tell a served route
  from an unserved one; only a `@QuarkusTest` driving real HTTP can (`McpEndpointRoutingIT`, #3371).

## KQ-14

- **An `Error` thrown in a FIELD INITIALIZER fails bean construction, and CDI then fails every
  injection point of that bean — including endpoints that never use it.** `OnnxFraudModel` documented
  "a load failure leaves `session` null, so `scoreShadow` returns null", and could not do it: the
  native library surfaces as `ExceptionInInitializerError` wrapping `UnsatisfiedLinkError` — both
  `Error`s, not `Exception` — thrown by `OrtEnvironment.getEnvironment()` in a field initializer,
  outside the `try` that catches `Exception`. So `GET /api/v1/fraud/review-queue`, a read-only analyst
  query that never touches a model, answered **500 on every call** because the bean is in its graph
  (#3376). Two rules: anything crossing into native code (`System.load`, JNI, `OrtEnvironment`) must be
  caught as `Throwable`, and a bean whose construction can fail belongs behind a nullable field, never
  a direct initializer. Grep for the shape: `private val x: T = SomethingNative...()` in an
  `@ApplicationScoped` class.

## KQ-15

- **`@ApplicationScoped` is LAZY — an `init {}` guard or warning does not run at boot.** Quarkus
  creates the bean via a client proxy on first use, so a constructor that logs "this config is
  DEV-ONLY" or `check()`s a go-live flag stays silent until the first request that touches it — which
  for a rarely-called path can be never, or worse, the exact moment it's too late. Found live in
  `PdfBoxPadesSealAdapter` (#1299): it warns that every PAdES seal is "worthless as evidence" without
  a real keystore, and that warning had never once appeared in a pod log, while
  `require-trusted-issuer` — documented as "refuses to **start**" — would have thrown on a *request*,
  long after the deploy went green. Add `@Startup` (`io.quarkus.runtime.Startup`) to any bean whose
  `init` is a boot-time gate or a config-sanity warning.

## KQ-16

- **A plain (non-`suspend`) `@Scheduled` method carries NO Vert.x context** — Quarkus invokes it on a
  bare `executor-thread`, so a body of `runBlocking { … }` around a reactive Panache call throws
  `HR000068` and the job aborts having done nothing, silently (the throw lands before the per-item
  try/catch). Make it a `suspend fun` — the unanimous fleet convention.
  `VertxContextSupport.subscribeAndAwait` is not the fix: it swaps one blocking bridge for another
  and *throws* if ever called from an event loop, so it breaks the day the method gains
  `@NonBlocking` or a virtual thread. Five schedulers, three of them money-path, had **never** run
  (#2148, #2187). Now a hard rule:
  `rules.yaml: scheduled_methods` + `.github/scripts/check-no-runblocking-in-scheduled.py`.

## KQ-17

- **A test that calls a `@Scheduled` method directly cannot see that bug** — the direct call supplies
  the very Vert.x context the scheduler does not, so it passes against broken code (and where
  `%test.quarkus.scheduler.enabled` is `false`, as in ledger and billing, the scheduler class is
  structurally invisible to every test). Drive the REAL cron from a `@TestProfile` that re-enables
  the scheduler and shrinks the cron expression: `StandingOrderExecutionSweepIT`,
  `LedgerSchedulerVertxContextIT`, `CnbIngestionSchedulerVertxContextIT`. Footgun inside that
  profile: a `QuarkusTestProfile` loads in a **different classloader** from the test class, so a
  companion object initializes twice — a randomized id in `getConfigOverrides()` hands the scheduler
  one value and the assertion another. Use literals.

## KQ-19

- **A Kafka `group.id` / `auto.offset.reset` written as a YAML key never reaches the connector.**
  SmallRye Config's YAML source quotes any leaf map key containing a literal dot, so
  `group.id: foo` under `mp.messaging.incoming.<channel>:` registers as the property
  `…<channel>."group.id"` — quotes included — and `KafkaConnectorIncomingConfiguration`'s plain
  `getOptionalValue("group.id", …)` never finds it. **Nothing errors**; the connector silently uses
  its own default. Set it from a real config source instead: a `<svc>-msg-override.yaml` ConfigMap
  with `override.properties` + `config_ordinal=500` (`openbank-transaction-service` is the worked
  example, and documents it in place). Do NOT just delete the YAML key — local dev and tests read it
  fine, and it is only the deployed path that breaks. **The trap is that six services look correct
  and are not the same kind of correct:** their `group.id` happens to equal
  `quarkus.application.name`, which is what the fallback produces, so the broken key is a no-op —
  until someone renames a service or gives a channel its own group. Those same six declare
  `auto.offset.reset: earliest`, where **no such coincidence is available**, so the effective value
  is the connector default and not the one in the file. Fixing that is not a config tidy-up: forcing
  `earliest` onto a consumer group running as the default re-reads the topic from the beginning, a
  mass replay on money-path channels. `check-kafka-dotted-keys.py` ratchets it (enforced in
  `Validate manifests`) — new occurrences fail, today's six are baselined against #2945, and a
  baseline entry that becomes covered is reported too (#686, #2945).

- **Code that copies connector settings by prefix receives the quotes too.** Stripping
  `mp.messaging.connector.smallrye-kafka.` from `Config.propertyNames` yields `"security.protocol"`,
  quotes included, and a hand-built Kafka client ignores it without an error. The SmallRye channels do
  not show the problem, because Quarkus also feeds them every `KAFKA_*` variable directly.
  account-service's restriction-coverage Admin client therefore ran PLAINTEXT against the TLS
  listener, read TLS bytes as a message length and died with `OutOfMemoryError: Java heap space` on a
  heap with room to spare; every account without a
  known active restriction had UNKNOWN standing. The Testcontainers IT was green
  because its broker is PLAINTEXT. Remove the quotes, and test against the real `application.yaml`
  plus the deployed variable names (`KafkaAccountRestrictionCoverageConfigTest`).

## KQ-20

- **A "successful no-op" result and a real success must not share a boolean — an off-by-default
  adapter then reports as a working one, and no signal anywhere disagrees.** `PushResult.skipped()`
  (returned when `openbank.notification.push.apns.enabled=false`) carries `success = true`, and the
  fan-out asked `count { success }`. So every push in an environment with no APNs credentials was
  counted as delivered, the row committed `SENT` with `sentAt` set, and the outcome event announced
  a delivery that never left the process. Three things made it unrecoverable from telemetry: the
  channel emitted **no metric at all** (one class in that whole service touched `MeterRegistry`), a
  200 from APNs means *accepted*, not delivered — APNs issues no receipt, so delivery is not
  observable server-side at any effort — and the disabled path is the *quiet* one, so there was no
  error to find. It shipped that way and a customer reported it. Two rules: give a
  skipped/disabled/no-op outcome its **own enum value**, never a flag shared with success (`PushResult.outcome`
  is now `ACCEPTED | SKIPPED | FAILED`); and name the metric for what you can actually establish —
  `accepted`, never `delivered`. Then alert on the success state: "adapter skipping and accepting
  nothing" is the alert that was missing, not an error rate. The same shape is anywhere a stub, a
  dry-run or a feature-flagged-off adapter returns success — grep for `enabled` defaults of `false`
  next to a `success = true` return (ADR-0252 phase 0, #4348).

## KQ-21

- **`Instant.EPOCH` as a data-class default is a lie every test agrees with, and a non-null
  assertion is not a check.** `AuditEvent.timestamp` and `FlagExposure.timestamp` both defaulted to
  it; 23 of the 25 fleet `AuditEvent(` sites take the default, and `FlagExposure.of` — the KDoc's
  "typical call site" — never passed one. Nothing caught it because `isNotNull()` passes against
  1970-01-01, and `FlagExposureTest` already asserted *every other* field of `of()`. Assert
  **recency** (`isBetween(before, now)`), never non-nullity, for any field meaning "when did this
  happen" (#3882). Grep the shape: `: Instant = Instant.EPOCH`.

## KQ-22

- **A sentinel default that is right for a REPORT becomes a defect the day something ALERTS on it,
  and the alert's own comments will describe the value it wishes it had.**
  `DomainMetrics.registerWorkflowLiveness` seeded its age gauge from `Instant.EPOCH`, so
  `openbank_workflow_last_success_age_seconds` read ~1.8e9 seconds — decades — for any workflow not
  yet successful, including every workflow on a freshly started pod. Fine while the only consumer
  was the control-liveness-sentinel filing a daily finding ("never ran" is trivially over any
  threshold, no special-casing needed — the KDoc said exactly that). Then ADR-0237 added
  `WorkflowLivenessStale` (`age > 2 * expected_interval`, `for: 15m`) over the same gauge: for a
  daily job the threshold is 2 days and a fresh pod reported decades, so it fired **15 minutes after
  every deploy or restart, for every daily workflow**, until that workflow's next success — up to
  24h, across ~28 call sites, and no `for:` helps because the condition genuinely persists. Noise on
  the control that exists to make a dead scheduler visible is the one thing that hides a dead
  scheduler. Both the rule's comments and the ADR asserted the gauge was "seeded at registration —
  never as decades"; it was not, and the KDoc next to the code said so the whole time (#2239 Gap 2,
  fixed by #4208). **When you point an alert at an existing metric, re-derive its value at t=0 on a
  cold pod** — a boot-time reading is a fourth state next to healthy/degraded/absent, and prose in
  the rule is not evidence anyone did.

## KQ-23

- **Fixing a magnitude-based defect makes every test that discriminated BY that magnitude vacuous —
  silently, and they stay green.** The fleet's liveness tests asserted `age > FIFTY_YEARS_SECONDS`,
  and that one assertion was doing two unrelated jobs: at a startup site it meant "registered, not
  yet succeeded", and in the `a failed X run records no success` tests it was the *only* thing
  separating a failed run from a successful one. Seeding the gauge at registration makes both read
  ~0, so 18 services' failure-path tests would have kept passing while testing nothing. Before
  changing a sentinel value, grep every assertion that mentions it and ask what each one is really
  discriminating; where the answer is "the defect's magnitude", the test needs a different
  observable, not a retuned bound (here `openbank_workflow_success_recorded`, 0/1). Same family as
  the `isNotNull()` trap above, one step later: there the assertion never could fail, here it stops
  being able to.

## KQ-24

- **Before calling a wrong-looking value a live defect, find out whether anything READS it — a
  field no code path consumes is a latent trap, not corruption, and the two need different fixes.**
  The audit envelope above looked like the worst case (evidentiary record, append-only store), and
  was not stored at all: the only `AuditEventPublisher` implementation is the logging fallback,
  which did not reference `timestamp`; there is no entity, mapper or outbox for the type; and
  `FlagExposure` has zero production consumers. Cheap to establish — enumerate the interface's
  implementations, then grep the field name across `src/main` — and it changes the whole PR:
  urgency, blast radius, and whether the honest fix is the value or the wiring. It also surfaces
  the real bug next door — here, that `AuditConsumer` substitutes ingest time whenever a producer
  sends no event time, which 7 of its 21 topics do, so the row asserts business time it never
  measured (#3883, fixed by #3907). Note what the same rule then did to my own framing: I filed
  that as "the consumer reads `occurredAt`, the canonical envelope says `timestamp`", and the
  envelope reaches that topic never — `DomainEvent` declares `occurredAt`, so the consumer was
  right and only the missing-time case was real.

## KQ-25

- **Event payloads are built two ways here, and grepping for the JSON key finds only one of
  them.** Hand-built maps spell the key literally (`"settledAt" to batch.settledAt` in
  `ClearingEventPublisherImpl`) and a string grep sees them; a serialised data class
  (`objectMapper.writeValueAsString(DocumentGenerated(..., at = now))`) has no literal anywhere,
  the key existing only at runtime as a Kotlin property name. So `grep '"at"'` over
  `openbank-document-service` returns **nothing** while all three of its event types put `at` on
  the wire — a clean-looking no-hits answer about producers the probe structurally cannot observe
  (#3883). Enumerate event-time keys by reading the serialised TYPE, or a real message's payload,
  never by grepping quoted field names; and treat "no hits" over a codebase with two idioms as a
  fact about the probe. Same shape as the Pact bullet below on grepping `src/test` for the word
  "contract".

## KQ-26

- **A consumer that rethrows does NOT dead-letter unless that channel configures it — SmallRye's
  default `failure-strategy` is `fail`, which STOPS the channel.** Measured 2026-08-19: 44 incoming
  channels fleet-wide, **4** had a DLQ. So the #5698 sweep, which converted ~30 consumers from
  catch-and-ack to retry-then-rethrow across a dozen services, was on its way to trading silent data
  loss for a halted consumer — the exact outcome the original swallow comments were written to avoid
  — while every KDoc in it said "the connector dead-letters". Wire the DLQ in the same change that
  introduces the rethrow: `failure-strategy`, an **explicit per-service topic**, the `KafkaTopic` CR
  (topics are not auto-created) and the KafkaUser Write ACL. All four, or the rethrow wedges on the
  DLQ send instead (#5745, #5751).
  Two traps inside that. **The topic key is dotted, and the sibling bullet above applies** — but the
  conclusion the fleet drew from it was wrong. Several services carried a comment asserting an
  explicit DLQ topic was impossible *because* SmallRye quotes dotted leaf keys; true premise, wrong
  conclusion. Measured through the real `YamlConfigSource`: the dotted one-liner
  (`dead-letter-queue.topic: x`) is inert, the **nested** form resolves fine —
  ```yaml
  dead-letter-queue:
    topic: openbank.dlq.<service>.<channel>
  ```
  the same idiom already used for `value: deserializer:`. That false constraint suppressed the correct
  fix fleet-wide, and left transaction-service's money-path `payment-scheme-accepted` carrying the
  inert form — correct in the deployed pod only because its msg-override ConfigMap supplied the value,
  wrong locally and in every test. And **the implicit topic name is derived from the CHANNEL name,
  which repeats across services**: account-service and card-issuance-service both consume
  `delegation-events-in` with no override, so they already dead-letter into one shared topic and any
  alert scoped to one counts the other's records (#5752).

## KQ-27

- **A comment asserting current CONFIGURATION goes stale exactly like a report asserting current
  remote state.** Two agents in one session measured "this channel has no DLQ", wrote it into a KDoc,
  and were falsified within the hour by the PR that wired it — the same shape as the `NotificationOutcomeConsumer`
  KDoc they had just corrected for claiming a failure was "bounded and visible" when `PENDING` is also
  what an in-flight outcome shows. Write the **mechanism the code controls** ("the record is nacked;
  the connector's configured `failure-strategy` decides what follows") and let `application.yaml` answer
  what the value is today. A comment that names a config value is a claim with a shelf life, and nothing
  re-checks it.

## KQ-28

- **A fuzz/DAST job list showing a service is NOT evidence the service was tested — read what each
  job actually did.** The 2026-08-18 API-fuzz run reported 7 failures of 23 and exactly ONE was a
  finding about an HTTP surface; the other six never sent a request, and both failure kinds render
  identically in the job list. Two harness causes, both worth knowing: the datasource `username:`
  in `application.yaml` is often a config EXPRESSION (`${POSTGRES_USER:openbank}`), and taken
  verbatim into `docker run -e POSTGRES_USER=` / `pg_isready -U` it can never succeed — vop and
  settlement had therefore NEVER been fuzzed; and six services register a Temporal worker at
  `StartupEvent`, so with no Temporal present transaction-service failed to boot outright while
  lending, sepa-payment and domestic-payment retried past the deadline. Every registrar carries a
  disable switch, and since the `temporal-worker-switch-naming` gate (2026-09) all of them follow
  one convention — `openbank.<service>.worker.enabled` — so the harness derives the property from
  each registrar's own `@ConfigProperty` rather than listing names. This matters beyond the lane: the `pentest`
  attestation is earned by this workflow with its run URL as `ref`, so while a service could not be
  fuzzed, C7=Bank-grade was blocked on an event that could not happen for it.

## KQ-30

- **Idempotency lookup-then-save is a race, not a guard.** Two concurrent requests carrying the
  same `Idempotency-Key` can both pass a `find`-then-`persist` check and both proceed. Reserve the
  key atomically first (Redis `SET NX`, or a Lua script) and save with a compare-and-set that never
  overwrites a *different* request fingerprint stored under the same key; release the reservation
  only on failure — never after a committed success and never on a replay. A durable DB-level dedupe
  table must also compare the fingerprint, not just the key's presence, or eviction from Redis lets
  the first payment's key replay against a different payload (#10922, #10948, #10958).
