# Library compatibility, fuzzing and recovery

Shared libraries are validated independently as well as through consuming services. Changes to
the source-bearing libraries, currently `domain`, `runtime`, `finance`, `lending`, `iso20022`,
`temporal` and `testing`, must preserve their public JVM contracts and pass their existing lint and coverage ratchets.
The umbrella module re-exports libraries and has no separate public classes to snapshot.

## ABI checks

Each module enables the Kotlin Gradle plugin's ABI validation. Its generated
`api/openbank-libs-<module>.api` is the reference for `checkKotlinAbi`, which also runs through
the normal `check`/`build` lifecycle. Missing snapshots and signature differences fail the check.

For example:

```sh
./gradlew :openbank-libs-lending:checkKotlinAbi
./gradlew :openbank-libs-lending:updateKotlinAbi
```

Run the update only after reviewing the API change. A changed snapshot does not make a removed
method compatible: retain an old overload or plan an explicit incompatible transition. Generated
snapshots retain Kotlin's canonical formatting. Do not hand-edit their declarations.

`CreditQuoteBinaryCompatibilityTest` compiles a Java consumer against the original four-argument
quote API, removes the old implementation stub and executes the unchanged consumer bytecode with
the actual current library. This checks linkage in addition to snapshot drift. ABI checks do not
establish REST, event, serialization or behavioral compatibility; those need their own contracts.

## Repository conformance time

`OutboxRepositoryV2ConformanceIT` checks the persisted retry schedule, including status,
attempt count, jitter bounds, backlog and claim eligibility. Database calls can outlast a
short retry delay, so a test must control claim time to distinguish before-deadline rejection
from a row that has legitimately become due.

The optional protected `setClaimTime` callback fixes the repository's claim clock at the
requested instant for the backoff case. Its default is `null`: existing adopters require no
override and retain their wall-clock behavior. An opted-in adopter checks rejection immediately
before the stored deadline and claimability at that deadline without changing the retry policy.

AML enables its alternative clock only in the repository-conformance test profile and restores
real time after each case. Its additional integration regression lets real time pass beyond the
maximum first-retry delay while holding claim time before the deadline, then advances claim time
past it. The checks exercise the real repository and database; they do not replace the eligibility
predicate with a mock. Keep clock control confined to the test profile when adopting the callback.

## Outbox native row projections

The shared Panache repository derives its claim and peek projections from Hibernate's mapping
of the concrete entity. Unmapped additive table columns stay outside native entity hydration;
mapped service extensions, inherited columns, physical discriminators and claim tokens remain
included. Rows still pass through the entity's `toEntry()` override, including traced outboxes.
The projection is cached per repository and metamodel identity, without a schema query.

These native row reads require physical columns from one outbox table. Formula or secondary-table
mappings fail before the native claim is created rather than silently omitting mapped values.
The public one-argument `OutboxSql` templates retain their wildcard behavior for compatibility;
direct template callers remain responsible for their result mapping. Existing service-specific
projections and the public `OutboxTableShape` constructor are unchanged.

Real ORM/database regressions add unmapped columns and verify ordinary, traced and fenced rows.
The plan gate exercises the projected renderer with the existing negative control and buffer bound.
Neither these tests nor a compatible schema expansion authorizes a mixed-dispatcher cutover.

## XML output construction and isolation

ISO builders create output DOMs through `SecureXml.newDocument()`. A private, lazily initialized,
hardened builder is used only for empty-document creation under a short lock. Each call returns
a separate document; subsequent DOM mutation and serialization belong to that caller. Input
parsing continues to use separate hardened builders, and each serialization uses its own
transformer. Never expose or reuse the private output builder for parsing.

`SecureXmlTest` verifies concurrent document ownership/content isolation and recovery after
rejected XML. The existing namespace, XSD and external-entity rejection tests remain applicable.
`Iso20022FuzzRecoveryTest` additionally checks escaped output values, deterministic malformed-wire
mutations, typed status-reader failures and invalid-to-valid recovery on the same reader and
validator instances.

`Semt002Reader` (custodian statement of holdings) parses uploaded input through `SecureXml.parse`,
so DOCTYPE and external entities are refused like every other reader here. It reads elements by
local name; the vendored semt.002.001.11 XSD is a working subset validated only against the test
fixtures. Its quantity dimension maps to `PortfolioQuantityBasis` in libs-domain, which treasury
and tax-reporting share so neither infers a dimension from the CFI.

The existing `Iso20022Bench.buildPacs008` workload measures the allocation effect. Compare results
using the same JVM, heap, collector, workload and multiple forks. Allocation budgets are not raised
to hide regressions; throughput and timing observations need comparable hardware and load.

## Validating and reading ISO 20022 input

Use `reader.validateAndRead(xml)` when the entire message must match the bundled XSD before
the application can use the result. The pacs.002, pacs.004, pacs.008, pacs.009 and semt.002
readers feed SAX events through a schema-specific `ValidatorHandler` directly into per-message
fields. A malformed tail invalidates the entire message. The validated path builds neither a DOM
nor an element index. It buffers split text for the current field, the requested service levels
and one set of values per securities holding. Only after validation succeeds does it construct
the result.

Standalone `read` streams SAX events without XSD directly into the requested fields. Each call tracks the
depth of matching sections and collects text only inside selected leaves. It consumes the entire
input before returning. PACS counts transactions across namespaces and extracts values only from
the expected namespace. Preserve the distinction between direct children and descendants when
adding a field. SEMT reuses one set of fields across holdings and retains the resulting positions.
A malformed tail takes precedence over a holding error.

The validated handlers rely on the pinned schema for required elements and nesting. When extending a
schema, check for new uses of the same leaf name in other sections. Compare both reader paths
on matching documents, especially account IDs, bank identifiers and transaction status codes.

Reuse reader instances across messages. Standalone reads share up to eight idle hardened SAX
parsers. Each validated reader separately retains up to eight idle parser and validator pairs
bound to its schema. Each call owns its parser exclusively. If all are busy, a call creates a
fresh parser without waiting. Surplus parsers are released when the idle slots are full.
The limit applies to idle objects only. It does not cap concurrent XML work or memory.
Per-document handlers are detached after parsing and failed parses never return to the pool.
Use typed exceptions for malformed input because parser diagnostic text can vary.

The combined
operation fails fast with the reader's parse exception. Use `Iso20022Validator.validate` for
a list of schema violations and `read` when the caller only needs extraction and reader checks.
In particular, `Semt002Reader.read` continues to accept compatible statement revisions.

## Canonical JSON allocation and compatibility

`CanonicalJson` sorts a copied array of object entry references instead of allocating a
key/value pair for each property. Keys are validated as strings before sorting, and ordering
still uses Kotlin/JVM string comparison (UTF-16 code units). Callers must keep the input map
stable during serialization. Escaping, number formatting, nested values and invalid-key
rejection remain unchanged, preserving the canonical bytes consumed by audit hashes and signatures.

Validate allocation changes with the existing canonical JSON and audit-chain tests and compare
before/after bytes and rejection messages. Run the existing allocation guard with unchanged
budgets; compare repeated forks under the same JVM, heap, collector and workload. Workstation
allocation measurements do not establish CI hardware performance or latency improvements.

## Fuzz findings become regression cases

The pacs.008 Jazzer target exercises both the reader and XSD validator. For each arbitrary input,
only the documented typed reader rejection is accepted. The target then builds a fresh complete
message and requires XSD validity plus exact recovered fields. A raw exception or failed recovery
is a finding. The public seed is a reader example and is not the positive XSD oracle.

Compile and run the deterministic corpus checks from the repository root:

```sh
./gradlew :openbank-libs-domain:classes :openbank-libs-iso20022:classes
./gradlew -p fuzz/ossfuzz test shadowJar
```

Use a JDK 25-compatible Jazzer driver for coverage-guided runs. Record driver/JVM versions,
budgets, source revision, findings and execution count. Retain each fixed finding as a regression
fixture and replay it before continuing fuzzing. The validator's coordinate-free SAX failure
has a permanent synthetic fixture under `openbank-libs-iso20022/src/test/resources/iso20022/regressions`.
Unexpected infrastructure failures must not be swallowed as successful input rejection.

Generated corpus, crash artifacts and full logs belong outside tracked sources while a finding
is being classified. Follow the private advisory process for a security finding. A bounded fuzz
run with no finding is evidence for that run, not proof that every possible input is safe.

## CI evidence and delivery

`libs-quality.yml` derives build/test/ABI/coverage tasks from source-bearing library modules,
checks ABI snapshots and existing coverage floors, runs the standalone fuzz corpus tests and uploads JUnit results. `cflite-pr.yml` runs the
coverage-guided targets; its result must be inspected separately from the deterministic tests.
Four intentionally disabled negative conformance fixtures in `libs-testing` are reported as
skipped; the conformance self-test exercises their rejection directly.

`OutboxDeadLetterAlertNamingTest` in `libs-runtime` compares the selectors in the Payments,
Billing, and Referral Prometheus rules with the metrics the library registers. When adding a
rule file to that test, declare it as a relative input to Gradle's `test` task so a rule-only
edit invalidates the cached test result. Module selection and test result reuse are separate
decisions.

The shared dependency graph selects transitive consumers, including umbrella dependencies.
Deployment excludes recognized test-only edges; CI includes them. Unknown syntax or ambiguous
dependency ownership selects the complete supplied fleet. Code updates use coherent consumer
images and the existing staged rollout. Broader fleet rollback and external contract evidence
remain separate from library-level recovery tests; see [ADR-0346](../../docs/adr/0346-shared-library-delivery-and-quality-evidence.md).

## Blocking evidence and module discovery

`library_quality_scope.py` discovers source-bearing library directories rather than maintaining a
fixed module list. New libraries must enable ABI validation and commit a nonempty canonical snapshot;
missing ABI or coverage tasks fail the actual Gradle invocation. Benchmark and detekt plugin modules
are build tools with independent lanes, not consumer runtime libraries. Finance retains its existing
96% coverage floor. The planner fixtures prove that an unknown future library is selected and one
without ABI evidence is rejected.

The required Services CI `all-green` gate additionally checks the exact PR head's completed
`libs-quality.yml`, `cflite-pr.yml` and `libs-bench.yml` workflow results for applicable paths.
Missing/in-progress evidence waits within a bounded deadline; cancellation, failure and skipped runs
cannot stand in for a pass. Only the pinned workflow paths and `pull_request` event count. The same
path filters trigger all three proof workflows. API unavailability fails closed.

Coverage-guided fuzz failures are no longer advisory. Allocation comparisons use `--enforce`;
wall-clock timing remains report-only except for explicitly declared product interpreter bounds.
`check-bench-alloc-baseline.py --ratchet-baseline --results <jmh.json> --measurement-revision <commit> --measurement-os <os> --measurement-arch <arch>` lowers only the measured
existing allocation entries, preserves unrelated budgets/latency metadata and rejects increases or
invalid measurements. Use repeated comparable forks before committing a measured ratchet.

The ISO output allocation ratchet was measured on 2026-10-23 at source `d1546bb27e` (quality
changes do not alter XML production code): JMH 1.37, Temurin 25.0.4.1, SerialGC, 512 MiB heap,
5 forks, 3 × 1-second warmup and 3 × 1-second measurements. Fork means were approximately
20,800–20,880 B/op; the combined result was 20,864.2 B/op. Only that measured allocation entry
was lowered from 63,432.3 B/op; unrelated budgets and the declared interpreter latency bound
were retained. Timing was measured under concurrent workstation load and is not a latency claim.

Runtime mutation protection uses the same PIT target and exclusion sets as the scheduled lane.
`libs-quality.yml` now runs its 70% Gradle-enforced floor and uploads the mutation XML; the separate
authorization lane retains its own verdict. The local 2026-10-23 report detected 217/304 mutations:
196 KILLED, 21 TIMED_OUT, 46 SURVIVED and 41 NO_COVERAGE. A timeout is recorded separately, not
presented as an assertion kill. The older 192/292 report is not an identical-source baseline.
The new scoped idempotency transition, post-suspension failure and non-null outbox getter tests
preserve actual behavior; remaining/equivalent mutations still need review under #11479.

## Library versions and the Quarkus BOM

`openbank-libs-runtime`, `openbank-libs-temporal` and `openbank-libs-testing` write most framework
versions as literals, because importing the Quarkus BOM would constrain their consumers. A literal
does not move with a platform bump. The `openbank.quarkus-bom-alignment` convention plugin adds
`verifyBomAlignment`, which `check` runs:

```bash
./gradlew :openbank-libs-runtime:verifyBomAlignment
```

It reads the dependencies and constraints declared on `api`, `implementation`, `compileOnly`,
`compileOnlyApi`, `runtimeOnly`, `testImplementation`, `testCompileOnly` and `testRuntimeOnly`. It fails
when:

- a declared version differs from the fleet `force()` pin in `openbank.dependency-vulnerability-pins`,
  or, without a pin, from the version the BOM manages, including a version taken from the version catalog;
- a fleet pin is below the BOM's version, unless the plugin's `fleetPinsBelowBom` names it together
  with that BOM version, so the entry stops applying when the BOM moves;
- there is no declaration it can compare;
- an exception no longer matches anything.

Limits: dependencies on other configurations are not read. A version set only through `prefer` or
another rich constraint without a required version is not seen. Coordinates that neither the BOM
manages nor a pin covers are not checked, nor is an `org.jetbrains.kotlin` declaration at the catalog's
`kotlin` version (it follows the compiler; one at another version is reported against the catalog's). Versions are ordered by their leading dot-separated numbers;
qualifiers are ignored.

Fix a failure by changing the literal; never downgrade to satisfy it. A new version also needs its
entries in `gradle/verification-metadata.xml`. When a declaration has to differ, add an exception
with the reason to that module's build file:

```kotlin
import com.openbank.buildlogic.BomAlignmentExtension

configure<BomAlignmentExtension> {
    exceptions.put("group:artifact:version", "why this version differs")
}
```

Remove an exception once the version is aligned.
