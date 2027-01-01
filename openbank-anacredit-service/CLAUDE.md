# openbank-anacredit-service — agent notes

AnaCredit granular credit-exposure reporting (**ADR-0037**), port **8137**. Hexagonal per ADR-0002;
the `domain` package has **zero** framework imports. **Derive-only**: it renders the regulatory
credit dataset and **moves no money and emits no events**, so it stays **off the money-path gate**
(no threat model / 2-approval requirement under ADR-0030) — it now **consumes** one event
(`lending-service`'s `loan.stage_changed`, issue #638) but that is a one-way read, not a return path.

## What it does

Builds the **AnaCredit credit dataset** (Reg. (EU) 2016/867, ČNB-collected) for a monthly reference
date from credit exposures — **overdrafts first**. Two regulatory rules carry the logic:

1. **Scope: legal entities only.** A debtor that is a natural person (household/consumer) is out of
   scope → excluded with reason `HOUSEHOLD_OUT_OF_SCOPE`.
2. **Materiality: €25 000 per-debtor commitment threshold.** Evaluated on the debtor's *total*
   commitment across all instruments (not per instrument). Below → `BELOW_THRESHOLD`. An instrument
   with neither commitment nor drawing → `NO_EXPOSURE`.

Reportable instruments map to the credit/financial dataset row:
`outstandingNominalAmount = drawn`, `offBalanceSheetAmount = max(committed − drawn, 0)` (undrawn
commitment), `arrearsAmount`, `defaultStatus`. The return carries both the rows and an **exclusion
audit trail** explaining every dropped instrument.

## Layout

- `domain/model/CreditExposure.kt` — the instrument as the feed sees it (+ `offBalanceSheetAmount`).
- `domain/eligibility/AnaCreditEligibilityPolicy.kt` — pure scope + threshold gate.
- `domain/report/` — `AnaCreditCreditRecord`/`AnaCreditReturn`, `AnaCreditReturnBuilder` (groups by
  debtor, aggregates EUR commitment, applies the policy, maps) + `AnaCreditMapper`.
- `application/` — `AnaCreditService` + in/out ports (all `suspend` — see below).
- `infrastructure/persistence/` — `CreditExposureEntity` (reactive Panache) +
  `PostgresCreditExposureRepository` (ADR-0037 v2, the `openbank-product-catalog` pattern):
  Postgres-backed, durable across restarts. Schema: `db/migration/V2__create_credit_exposures.sql`.
- `infrastructure/rest/AnaCreditResource.kt` — `POST /api/v1/anacredit/exposures` (upsert),
  `GET /api/v1/anacredit/exposures`, `GET /api/v1/anacredit/returns/{referenceDate}` (render).
- `domain/model/LoanStageProjection.kt` + `application/port/out/LoanStageProjectionRepository.kt` +
  `infrastructure/persistence/{entity,repository}/LoanStageProjection*` — the durable "last known IFRS
  9 stage per loan" projection (issue #638). **The one piece of real Postgres persistence in this
  service** — narrowly scoped to this table; `CreditExposure` itself is untouched and still in-memory.
- `application/LoanExposureCaptureService.kt` — the monthly loan-book capture (#9890): lending's book as of
  the month end is the source of positions, `loan_exposure_facts` the independent control, party the debtor
  type, fx the CNB fixing. Stored insert-only in `loan_exposure_capture`/`loan_exposure` (V4); the newest
  capture of a date feeds the return. Facts are re-checked when a return is built, and a full repayment is a REPAID fact with `loanStatus` CLOSED,
  never ENDED. **Never default a value a source did not supply**: the loan goes to
  `loanCoverage.unresolved`. Natural persons' loans keep their identifiers only.
- `infrastructure/kafka/LoanStageEventConsumer.kt` — `@Incoming("lending-events-in")`, consumes
  `openbank-lending-service`'s `loan.stage_changed` (topic `openbank.lending.events`) and applies it to
  the projection via `LoanStageProjectionRepository.applyIfNewer` (idempotent, keyed on loanId +
  strictly-newer `eventTimestamp` — an out-of-order or duplicate event can never regress the stage).
  Same shape as `kyc-service`/`aml-service`'s `PartyEventConsumer`.

## Persistence (ADR-0037 v2)

`CreditExposureRepository` methods are `suspend` — the fleet/libs reactive convention (Mutiny `Uni`
bridged to coroutines via `awaitSuspending`; see `PostgresCreditExposureRepository`). The table is
fully relational (one scalar column per `CreditExposure` field), unlike product-catalog's
document-shaped JSONB `doc` — every field here is a first-class report/threshold attribute, not
opaque payload. `debtor_id` is indexed because the €25 000 threshold is evaluated per-debtor across
all their instruments on every `AnaCreditReturnBuilder.build()` call.

A repository/`suspend`-calling `@QuarkusTest` (e.g. `PostgresCreditExposureRepositoryIT`) must run its
body on a Vert.x duplicated context — a plain test thread has none and fails with "No current Vertx
context found". Bridge via `VertxContextSupport.subscribeAndAwait` (mirrors
`openbank-ledger-service`'s `JournalPartitionMaintainerIT`); each test needs an explicit `: Unit`
return type or JUnit5 silently skips it (Kotlin `fun x() = expr` footgun).

## Build / test

```
JAVA_HOME=$(/usr/libexec/java_home -v 25) ./gradlew :openbank-anacredit-service:test --offline
```
The domain tests are pure JUnit (fast, no boot); `AnaCreditResourceTest`/`AnaCreditSecurityTest` are
`@QuarkusTest`s that do **not** need Postgres/Kafka (in-memory `CreditExposure` feed only, via
`it/PostgresTestResource.kt` where a repository test needs Postgres specifically —
`PostgresCreditExposureRepositoryIT` uses it directly); `AnaCreditContractTest` pins
`openapi.yaml info.version` to `version.txt`. `AnaCreditBootSmokeIT` and
`LoanStageProjectionRepositoryIT` DO need real infra and use `PostgresRedpandaTestResource`
(Testcontainers Postgres + Redpanda, mirrors `balance-service`/`party-service`) — the boot smoke test
needs both since it now boots the Postgres-backed `CreditExposure` store (ADR-0037 v2) and the Kafka
loan-stage consumer (issue #638) together. `quarkus.devservices.enabled` stays `false` in `%test` for
the fast unit/contract tests; the Testcontainers-backed classes supply their own connection
properties directly via `QuarkusTestResourceLifecycleManager`, bypassing Dev Services entirely.

## v1 non-goals (documented in ADR-0037; persistence itself shipped in v2)

- **No ČNB submission transport** (SDMX/statistical-reporting channel) — renders only.
- **No counterparty reference dataset** golden-sourcing; **no quarterly accounting dataset**.
- **Registered exposures (overdrafts) come in via REST only** — no consumer of `balance.overdraft.*` exists.
  Loans come from the monthly capture above, not from `loan_stage_projection` (it has no history).
- **EUR-equivalent commitment is supplied** (`committedAmountEur`) — FX conversion for the threshold
  of a registered exposure is the caller's responsibility (`openbank-fx-service`).
