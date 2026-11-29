# Mutation testing

The money-path domain and its application use cases are covered by PIT. The suite exercises domain-event wire contracts, accrual and capitalization evidence, shadow-decision lineage, and withholding-tax remittance fields.

Run it locally from the repository root:

```bash
./gradlew :openbank-interest-service:pitest --console=plain
```

PIT writes `build/reports/pitest/mutations.xml` and an HTML report. The weekly workflow runs the same task and publishes its result through test intelligence.

## Latest local result

| Measure | Before this suite | After this suite |
| --- | ---: | ---: |
| Mutation score | 66% | 92% |
| Mutants generated | — | 109 |
| Killed | — | 100 |
| Survived | — | 9 |
| No coverage | — | 0 |
| Line coverage | — | 247/247 |

The nine surviving mutants all remove Kotlin runtime null-check intrinsics. They do not expose an untested business branch; no production code or PIT exclusions were changed to hide them.
