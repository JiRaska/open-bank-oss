# Mutation testing — openbank-card-processing-service

openbank-card-processing-service sits on the card money path (authorizations,
clearing, disputes, tokens), so a green unit suite is not evidence that its
lifecycle policies are exercised. PIT mutation testing closes that gap by injecting
faults (mutants) into the decision-logic packages and checking that the test suite
kills them — a surviving mutant is a test that does not actually cover the
behaviour it claims to.

## What is mutated, and what is not

`targetClasses` is `domain.model.*` + `domain.policy.*`: the aggregates and the
pure lifecycle policies, where a surviving mutant is a refused check that never
fired. The `domain.event.*` payloads are deliberately NOT mutated — they are
serialised data carriers whose wire shape is owned by the Kafka schema-versioning
contract tests; a mutated getter on a data class is noise, not signal (the
ADR-0063 thin-domain criterion, applied per package).

## Configuration

PIT runs via the `info.solidsoft.pitest` Gradle plugin in `build.gradle.kts`.
PIT's `*` glob does NOT cross package boundaries, so each test package is listed
explicitly (`domain.*`, `domain.model.*` and `usecase.*`). Omitting `domain.model.*`
would leave the aggregate suites in the ordinary test gate but report their mutants
as NO_COVERAGE in PIT.

- `mutationThreshold = 0` — CI never fails on the kill rate; the baseline below is
  the number to move, not a gate to game.
- Reports are written to `build/reports/pitest/` (XML + HTML).

## Measured paydown (2026-11-29, local, `./gradlew :openbank-card-processing-service:pitest`)

| Metric | Value |
|---|---|
| Mutations generated | 69 |
| Killed | 62 (90%) |
| Survived | 6 |
| NO_COVERAGE | 1 |
| Line coverage of mutated classes | 111/113 (98%) |
| Test strength | 91% |

The weekly run before this paydown killed 42 of the same 69 mutants (61%). The six
survivors remove Kotlin `Intrinsics` null-check calls; the remaining NO_COVERAGE entry
is the private dispute companion's generated getter. `DisputeAndTokenTerminalRulesTest`
and `CardDomainAggregateTest` execute the aggregates directly and assert status rules,
merchant and wallet attribution, dispute/evidence fields, independent spend buckets,
and exact accounting-day/month boundaries. The event payloads stay excluded per the
criterion above.

## How to run

```bash
./gradlew :openbank-card-processing-service:pitest
```

The kill rate for a run is in `build/reports/pitest/mutations.xml` (`status`
per `mutation` element) or summarised in `build/reports/pitest/index.html`.
