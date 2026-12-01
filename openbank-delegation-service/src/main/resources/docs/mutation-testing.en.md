# Mutation testing — openbank-delegation-service

Delegation is a money-path service: a green suite is not sufficient evidence for
spend ceilings, grant admission, approval cardinality, recurring-payment signing
or disclosure limits. PIT injects faults into the domain model and checks that
the domain and application-use-case suites actually discriminate the faulty
behaviour.

## Configuration

PIT runs through the `info.solidsoft.pitest` plugin in `build.gradle.kts`:

- `targetClasses = ["com.openbank.delegation.domain.*"]` covers domain models,
  events and policies. Existing top-level `*Kt` holders are excluded; aggregate
  and event classes are not.
- `targetTests` selects `com.openbank.delegation.domain.*` and
  `com.openbank.delegation.application.usecase.*`.
- `mutationThreshold = 0` keeps the weekly lane advisory. The measurements below
  are evidence to improve, not a threshold to game.
- XML and HTML reports are written to `build/reports/pitest/` without timestamped
  directories.

## Measured result (2026-11-30, local clean PIT report)

| Metric | Before this paydown | After this paydown |
|---|---:|---:|
| Mutations generated | 963 | 992 |
| Killed | 658 (68.3%) | 943 (95.1%) |
| Survived | — | 43 |
| NO_COVERAGE | — | 6 |

The retained starting summary recorded only mutations generated and killed, so
its survivor and NO_COVERAGE split is deliberately left blank rather than
reconstructed. The final clean run examined 763 tests, executed 2281 mutation-test runs and
reported line coverage of 1602/1616 (99%) for the mutated classes. The added
evidence tests assert exact grant and event state, canonical amounts and IBANs,
signature and mandatory-group boundaries, recurring-payment rule selection,
spend arithmetic, terminal transitions and disclosure limits rather than merely
calling production code.

### Remaining mutations, without hiding them

The 43 survivors and six NO_COVERAGE entries remain visible in the report; no PIT
exclusion or threshold change was introduced.

- 32 survivors are removals of Kotlin `Intrinsics` null checks. Public Kotlin
  types already make the corresponding null inputs unrepresentable.
- Four surviving conditionals are reported in the synthetic `DelegationGrant`
  constructor at source lines 499–503 although the source file ends at line 496.
  They need bytecode/SMAP-aware classification and are not presented as killed.
- Two survivors concern logical conditions in `ApprovalRequest.satisfied` and
  `SigningEvaluation.satisfiable`; the suite already asserts both positive and
  negative combinations, so the residual entries need instruction-level review
  rather than another indiscriminate test.
- Two conditionals are equivalent under an adjacent guard or value invariant:
  `ExternalDisclosure.consumeView` repeats the same view-limit check after
  `requireReleasable`, and `SpendCeilings.headroom` renders both a zero and a
  negative input as a correctly scaled zero.
- The remaining three covered mutations concern `SigningPolicyEvaluator` loop
  bookkeeping and `SpendCeilings.evaluate`; they remain reported, not excluded
  or relabelled as successes without further bytecode analysis.
- Six NO_COVERAGE entries cover Kotlin property/default-dispatch sites in
  canonical payment amounts and register-derived signing policy. The test suite
  does assert canonical amounts and both empty and joint-mandate derivation, so
  these are coverage-attribution blind spots, not a licence to ignore the XML.

A result in this document describes only the tree on which it was measured. Test
Intelligence receives a new result only when the post-merge PIT workflow builds
and publishes its evidence envelope; a local XML report is not presented as an
already-updated Admin UI result.

## How to run

```bash
./gradlew :openbank-delegation-service:clean :openbank-delegation-service:pitest --console=plain
```

Read `build/reports/pitest/mutations.xml` for the status and location of every
mutation. A surviving mutation is a prompt to strengthen an assertion or add a
missing scenario, not automatically a production defect.
