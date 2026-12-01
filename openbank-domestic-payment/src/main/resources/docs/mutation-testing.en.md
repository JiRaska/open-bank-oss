# Mutation testing — openbank-domestic-payment

Domestic payment is a money-path service. A passing test that only invokes the
state machine does not prove that a reversed transition, lost idempotency key or
changed money boundary would be detected. PIT mutation testing supplies that
evidence for the domain model, events and scheme rules.

## Configuration

PIT runs through the `info.solidsoft.pitest` plugin in `build.gradle.kts`:

- `targetClasses = ["com.openbank.domestic.domain.*"]` covers domain models,
  events and errors. Existing top-level `*Kt` holders are excluded; aggregates
  and event classes are not.
- `targetTests` selects `com.openbank.domestic.domain.*` and
  `com.openbank.domestic.application.usecase.*`.
- `mutationThreshold = 0` keeps the weekly lane advisory. The result below is
  measured evidence, not a threshold to game.
- XML and HTML reports are written to `build/reports/pitest/` without timestamped
  directories.

## Measured result (2026-11-30, local clean PIT report)

| Metric | Before this paydown | After this paydown |
|---|---:|---:|
| Mutations generated | 210 | 210 |
| Killed | 144 (68.6%) | 202 (96.2%) |
| Survived | 14 | 6 |
| NO_COVERAGE | 52 | 2 |
| Line coverage of mutated classes | 233/280 (83%) | 277/280 (99%) |

The final clean run examined 234 tests, executed 363 mutation-test runs and
reported 97% test strength over covered mutations. Four new evidence classes
with ten tests assert payment state and money fields, delegated-spend snapshots
and hashes, held-payment event identity and exact scheme-error semantics.

### Remaining mutations, without hiding them

- All six survivors remove Kotlin `Intrinsics` null checks in
  `DomesticPayment.transitionTo` and delegated-spend idempotency hashing. Public
  Kotlin types already make those null inputs unrepresentable.
- Two NO_COVERAGE entries replace the boolean result of
  `DomesticSchemeErrorCode.retryable`. The direct domain test reads this getter
  and asserts `false`; PIT attributes the enum's inherited `ErrorCode` default
  getter to the enum declaration but reports no coverage. The XML is retained
  unchanged rather than excluding the enum or claiming both mutations died.

No production-code, PIT exclusion or threshold change was introduced. This local
measurement becomes Test Intelligence evidence only after the post-merge PIT
workflow publishes its evidence envelope.

## How to run

```bash
./gradlew :openbank-domestic-payment:clean :openbank-domestic-payment:pitest --console=plain
```

Read `build/reports/pitest/mutations.xml` for every mutation status. Survivors
are prompts to improve behavioural assertions, not automatic production defects.
