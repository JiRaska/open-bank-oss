# Mutation testing — openbank-ledger-service

The ledger is a money-path service: a green unit suite alone does not prove that
posting balance, statutory-close, FX-revaluation or participation guards would
fail when their decision logic changes. PIT injects faults into those domain
objects and checks that the domain and application-use-case suites discriminate
the faulty behaviour.

## Configuration

PIT runs through the `info.solidsoft.pitest` plugin in `build.gradle.kts`:

- `targetClasses = ["com.openbank.ledger.domain.*"]` covers the domain model,
  events and policies. Top-level `*Kt` holders are excluded; aggregate and event
  classes are not.
- `targetTests` selects `com.openbank.ledger.domain.*` and
  `com.openbank.ledger.application.usecase.*`.
- `mutationThreshold = 0` keeps the weekly lane advisory. The measurements below
  are evidence to improve, not a threshold to game.
- XML and HTML reports are written to `build/reports/pitest/` without timestamped
  directories.

## Measured result (2026-11-29, local PIT report)

| Metric | Before this paydown | After this paydown |
|---|---:|---:|
| Mutations generated | 489 | 489 |
| Killed | 329 (67.3%) | 425 (86.9%) |
| Survived | 158 | 62 |
| NO_COVERAGE | 2 | 2 |

The final run examined 671 test classes and reported line coverage of 1014/1015
for the mutated classes. The added evidence tests assert complete event and
aggregate state, receipt lineage, ordering, signed accounting movements, exact
validation failures and close-readiness blockers rather than merely calling the
code.

### Remaining mutations, without hiding them

The 62 survivors and two NO_COVERAGE entries break down as follows:

- 54 survivors are removals of Kotlin `Intrinsics` null checks. The public Kotlin
  types already make the corresponding null inputs unrepresentable; no PIT
  exclusion is used to hide these entries.
- Two NO_COVERAGE entries are Kotlin collection `throwIndexOverflow` guards in
  canonical-JSON builders, not an unexecuted accounting path.
- Four covered mutations are equivalent under the production invariant:
  zero-net result-allocation lines are removed before the closing-side `> 0`
  boundary; zero FX movement is skipped before its `> 0` boundary; a valid
  quarter's `from` is already normalised to its first month before the label's
  subtraction; and `FxRevaluedEvent.version` is the constant `0L`, so replacing
  its return with zero does not change behaviour.
- The remaining four covered mutations are also non-behavioural. Three carry
  source lines 156, 159 and 175 although `CloseReadiness.kt` and
  `CloseParticipation.kt` have only 139 and 171 lines: bytecode and PIT's HTML
  view place them in inlined Kotlin control flow rather than an unasserted
  business condition. The last changes `maxOfOrNull` replacement only when two
  work reports have the same `reportedAt`, so the returned instant is unchanged.
  None is counted as killed or suppressed.

A result in this document describes only the tree on which it was measured. Test
Intelligence receives a new result only when the post-merge PIT workflow builds
and publishes its evidence envelope; a local XML report is not presented as an
already-updated admin UI result.

## How to run

```bash
./gradlew :openbank-ledger-service:pitest --console=plain
```

Read `build/reports/pitest/mutations.xml` for the status and location of every
mutation. A surviving mutation is a prompt to strengthen an assertion or add a
missing scenario, not automatically a production defect.
