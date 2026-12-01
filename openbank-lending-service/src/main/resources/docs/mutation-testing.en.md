# Mutation testing — openbank-lending-service

openbank-lending-service is a money-path service, so a green unit suite is not
evidence that its money math is exercised: a test can pass against code whose
branches no assertion ever discriminates. PIT mutation testing closes that gap
by injecting faults (mutants) into `com.openbank.lending.domain.*` and checking
that the test suite kills them.

## Configuration

PIT runs via the `info.solidsoft.pitest` Gradle plugin in `build.gradle.kts`:

- `targetClasses = ["com.openbank.lending.domain.*"]` covers the pure domain and
  money logic per ADR-0002.
- `targetTests` selects domain and application-use-case tests.
- `mutationThreshold = 0` keeps the weekly lane advisory. The result below is
  measured evidence to improve, not a threshold to game.
- XML and HTML reports are written to `build/reports/pitest/` without timestamped
  directories.

## Measured result (2026-11-30, local clean PIT report)

| Metric | Before this paydown | After this paydown |
|---|---:|---:|
| Mutations generated | 338 | 338 |
| Killed | 229 (67.8%) | 330 (97.6%) |
| Survived | 41 | 8 |
| NO_COVERAGE | 68 | 0 |
| Line coverage of mutated classes | 99% | 531/534 (99%) |

The final clean run examined 198 tests, executed 730 mutation-test runs and
reported 98% test strength. Seven focused test classes now assert exact policy
boundaries, complete decision and risk-view evidence, loan-book ordering and
schedule fields, contract-number guards and lifecycle validation. In particular,
withdrawal reasons now have an exact minimum-length test, read-model codes and
rule ids are asserted directly, and loan books are assembled from deliberately
reversed UUID and installment input order.

### Remaining mutations, without hiding them

All eight survivors remain visible in `mutations.xml`; no exclusion or threshold
change was introduced.

- Seven remove Kotlin `Intrinsics` null checks in decision-evidence encoding,
  loan-book assembly and first-due-date calculation. Public Kotlin types already
  make the corresponding null inputs unrepresentable.
- The `DecisionEvidenceCodec.policyVersions` `< 0` boundary is equivalent to the
  original `<= 0` check at `split == 0`: both discard an empty policy key.

The previously surviving `sortedBy` installment comparator is now killed by a
test that supplies installments in reverse order and asserts exact installment
numbers 1 through 12 in the assembled read model.

A result in this document describes only the tree on which it was measured. Test
Intelligence receives a new result only when the post-merge PIT workflow builds
and publishes its evidence envelope; this local XML report is not presented as
an already-updated Admin UI result.

## How to run

```bash
./gradlew :openbank-lending-service:clean :openbank-lending-service:pitest --console=plain
```

Read `build/reports/pitest/mutations.xml` for the status and location of every
mutation. A surviving mutation is a prompt to strengthen an assertion or add a
missing scenario, not automatically a production defect.
