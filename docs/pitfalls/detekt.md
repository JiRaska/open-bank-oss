# detekt: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## DK-01

- **`MagicNumber` fires on the fleet-standard percentile triple — use the shared helper, don't
  redeclare constants.** `publishPercentiles(0.5, 0.95, 0.99)` is 3 violations per call site.
  `com.openbank.libs.observability.Percentiles` (openbank-libs-runtime) plus the
  `Timer.Builder`/`DistributionSummary.Builder` extension `standardPercentiles()` (#10932) replaced
  the ten fleet-wide copies of `private const val P50/P95/P99` — call `.standardPercentiles()`
  instead of declaring your own constants. Only `DomainMetrics` had ever accumulated an explicit
  `openbank-libs-runtime/detekt-baseline.xml` waiver for this; the rest avoided the rule via
  `ignoreConstantDeclaration` on their own now-redundant `private const val` fields, which the
  helper lets you delete outright rather than baseline.
