---
date: 2026-05-30
decision-status: accepted
delivery-status: shipped
authors: [OpenBank core-banking]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [regulatory-reporting, lending, compliance]
summary: "A derive-only openbank-anacredit-service builds the AnaCredit credit dataset for a monthly reference date starting with overdrafts, with eligibility, mapping and return assembly in a framework-free pure domain."
---

# AnaCredit granular credit-exposure reporting (overdrafts)

## Context

The multi-currency current account now grants **credit** in two shapes that did not exist when
the analytics layer (ADR-0022/0023) was drawn up: arranged + unarranged **overdrafts** on the
current account (`openbank-balance-service`, products `CURRENT_*`, `OVERDRAFT_PERSONAL`) and the
lending bounded context (ADR-0028). Any euro-area credit institution that books credit to legal
entities falls under **AnaCredit** — the ECB's *Analytical Credit Datasets* — established by
**Regulation (EU) 2016/867 (ECB/2016/13)** and collected nationally by the **ČNB** under its
statistical-reporting powers (zákon č. 6/1993 Sb. o ČNB; vyhláška o předkládání výkazů ČNB).
We have no AnaCredit feed at all, which is a hard go-live blocker the moment we book a reportable
corporate exposure.

AnaCredit is **granular, per-instrument** reporting — not an aggregate return. Its forces make it
a distinct bounded context rather than a view inside `openbank-analytics-sink`:

1. **It is a regulatory *return*, not a warehouse query.** `analytics-sink` (ADR-0022) is a generic
   event-fed ClickHouse sink with schema governance, WORM and erasure. AnaCredit needs domain logic
   the sink deliberately does not carry: scope tests, a reporting threshold, a fixed reference-date
   snapshot, and the ECB credit/financial *dataset* attribute mapping. Putting return-specific
   business rules into the generic sink would violate its single responsibility.
2. **Scope is narrow and counter-intuitive.** Under the current ECB scope AnaCredit covers credit
   to **legal entities only** — instruments whose debtors are *all natural persons* (households,
   sole consumers) are **out of scope**. So a consumer overdraft on `CURRENT_PERSONAL` is *not*
   reported, but a `CURRENT_BUSINESS` overdraft is. This exclusion is a pure, must-test rule.
3. **A per-debtor materiality threshold gates everything.** An instrument is reportable only if the
   debtor's **total commitment** at the institution is **≥ €25 000** at the reporting reference
   date. The threshold is evaluated *per debtor across all their instruments*, not per instrument —
   so the decision needs the debtor's whole book, not one row.
4. **Reference-date snapshot semantics.** The credit dataset is reported monthly as the state on the
   *last day of the month* (the reference date). Outstanding nominal, undrawn off-balance-sheet
   commitment, arrears and default status are all "as-of" values. This is a deterministic projection
   of exposure state onto a date — exactly the kind of pure function that must be unit-testable
   offline, independent of any warehouse.

We build the **overdraft credit dataset** first (the G7 plan item) because overdrafts are the credit
exposure the multi-currency account introduces directly; loans/mortgages (ADR-0028) reuse the same
machinery and follow.

## Decision

We will add a dedicated bounded context **`openbank-anacredit-service`** (hexagonal per ADR-0002,
port 8130), a **derive-only regulatory-reporting** service that builds the AnaCredit credit dataset
for a monthly reference date from credit-exposure state, starting with overdraft instruments.

**A) Pure domain owns the regulatory logic.** Framework-free (`domain` has zero framework imports):
- `CreditExposure` — one credit instrument as the feed sees it: `instrumentId`, `debtorId`,
  `debtorType ∈ {LEGAL_ENTITY, NATURAL_PERSON}`, `instrumentType` (v1 `OVERDRAFT`), native
  `currency` + `committedAmount` (the arranged limit / commitment) + `drawnAmount` (outstanding
  nominal), `arrearsAmount`, `defaulted`, and `committedAmountEur` (the EUR-equivalent commitment
  used for the threshold; FX sourcing is the caller's responsibility via `openbank-fx-service`).
- `AnaCreditEligibilityPolicy.assess(exposure, debtorTotalCommitmentEur)` → `Reportable` |
  `Excluded(reason)` with crisp reason codes: `HOUSEHOLD_OUT_OF_SCOPE` (all-natural-person debtor),
  `BELOW_THRESHOLD` (debtor total commitment < €25 000), `NO_EXPOSURE` (no commitment and no draw).
- `AnaCreditMapper.toRecord(exposure, referenceDate)` → the credit/financial dataset row:
  `outstandingNominalAmount = drawnAmount`,
  `offBalanceSheetAmount = max(committedAmount − drawnAmount, 0)` (undrawn commitment),
  `arrearsAmount`, `defaultStatus`, `instrumentType`, `currency`, `referenceDate`.
- `AnaCreditReturnBuilder.build(exposures, referenceDate)` — groups by debtor, computes each
  debtor's total EUR commitment, applies the eligibility policy per instrument, maps the reportable
  ones, and returns an `AnaCreditReturn(referenceDate, records, exclusions)` carrying both the
  reportable rows and an audit trail of *why* each excluded instrument was dropped.

**B) Thin hexagonal shell, derive-only, no money movement.** The service holds exposure state via an
out-port (`CreditExposureRepository`); v1 backs it with an in-memory store (the established
`openbank-product-catalog` pattern) and a REST in-port to upsert exposures and to render a return.
It **emits no events, posts no money, and opens no ledger entry** — it is a read/derive projection,
so it stays **off the money-path gate** (no threat model / 2-approval requirement under ADR-0030).

**C) Render, do not transmit (v1).** The service produces the dataset; it does **not** implement the
ČNB submission transport (the SDMX / ČNB statistical-reporting channel), counterparty *reference*
dataset golden-sourcing, or the quarterly accounting dataset. Those are explicit non-goals for v1.

## Alternatives considered

- **A view/projection inside `openbank-analytics-sink`** — reuse the ClickHouse sink and express
  AnaCredit as a materialised view. Rejected: pushes return-specific scope tests, the €25k
  per-debtor threshold and dataset mapping into a service whose charter (ADR-0022) is a *generic*
  schema-governed sink; couples a regulatory return's release cadence to the warehouse; and the
  logic still has to live somewhere unit-testable offline, which a SQL view is not.
- **A library in `openbank-libs` consumed by each credit service** — every credit service builds its
  own slice of the return. Rejected: AnaCredit's threshold is *cross-instrument per debtor*, so no
  single source service has the whole picture; you would still need an aggregator. A dedicated
  context is that aggregator.
- **Defer until lending (ADR-0028) ships loans** — wait and build loans + overdrafts together.
  Rejected: overdrafts are *already* bookable on the multi-currency account, so the obligation is
  already live; the machinery built here is exactly what loans plug into later.

## Consequences

**Positive**
- The granular reporting obligation is met by a single owner with pure, testable regulatory logic.
- Loans/mortgages/credit-card credit (ADR-0028) extend by adding `instrumentType`s and feeding the
  same `AnaCreditReturnBuilder` — no new return engine.
- Stays off the money-path gate: derive-only, no posting, fast to ship and to reason about.

**Negative**
- Another deployable service to operate (port 8130). Mitigated by the thin, v1 shell (now
  Postgres-backed — see the delivery note below — but still a single small service to run).
- v1 renders but does not transmit — a manual/just-in-time export step remains until the ČNB
  submission channel is wired (tracked as the explicit C non-goal).

**Neutral**
- Exposure state is fed in (REST upsert) rather than consumed from `balance.overdraft.*`
  events — event *ingestion* for the overdraft side remains a separate, not-yet-built follow-up.
  *Persistence* of that fed-in state, however, is durable as of v2 (below), not the in-memory map
  v1 originally used. **Update (2026-07, issue #638):** the first slice of an *unrelated* event
  ingestion follow-up shipped — see the loan-stage delivery note below.

## Delivery note (v2 — real persistence for CreditExposure)

v1 shipped with exposure state held in an in-memory `ConcurrentHashMap`
(`InMemoryCreditExposureRepository`), explicitly framed above as a mechanical, not architectural,
gap. v2 replaces it with a durable Postgres store: a Flyway-migrated `credit_exposures` table (one
row per instrument, scalar columns for every `CreditExposure` field) behind a reactive-Panache
`PostgresCreditExposureRepository` implementing the same `CreditExposureRepository` port — the
`openbank-product-catalog` pattern. The REST upsert/list/render calling convention is unchanged;
only the adapter behind the port moved. A Testcontainers-Postgres boot smoke test
(`AnaCreditBootSmokeIT`) now guards the "released but never booted against real infra" defect class
this repo has hit before.

**Still not built** (unchanged from v1, tracked as future work, not this v2 increment): no consumer
of `balance.overdraft.*` (or any other) events — exposures are still fed in exclusively via REST
upsert; no ČNB submission transport; no counterparty reference dataset golden-sourcing; no quarterly
accounting dataset. Event ingestion, when built, now has a durable store to land in rather than
needing its own persistence layer as a prerequisite.

## Delivery note (loan-stage event ingestion, issue #638)

The first slice of a separate, event-ingestion follow-up shipped ahead of the CreditExposure
persistence above: `anacredit-service` now consumes `openbank-lending-service`'s
`loan.stage_changed` event (published only on a genuine IFRS 9 stage transition, ADR-0028 Phase 3)
via a new `LoanStageEventConsumer` (`@Incoming("lending-events-in")`), and durably tracks "last
known stage per loan" in a new `loan_stage_projection` table — this service's first persisted
state (landed before the CreditExposure Postgres migration above, which is why each delivery note
frames its own change as a "first"; both are independently true relative to when each was written).
The write is idempotent and ordering-safe: it only applies an incoming event if its timestamp is
strictly newer than the projection's current value, so an out-of-order or redelivered event can
never regress the stage. This is intentionally narrow: the `CreditExposure` feed (the AnaCredit
credit-dataset model itself) is untouched — wiring the stage projection into the rendered return
(`AnaCreditReturnBuilder`, for `LOAN`-instrument-type exposures) is a separate, later increment.
`balance.overdraft.*` event ingestion for the overdraft side remains future work.

## Delivery note (loans in the return, issue #9890)

Term loans now enter the return. Once a month the service captures lending's loan book as of the month
end and keeps it as an insert-only snapshot; the return of that date reads the newest one.

- **The book is the source, the lifecycle facts are the control.** Facts alone would omit every loan
  disbursed before they existed. The book alone cannot show a loan that ended after the date, because
  lending keeps no status history; its facts reveal it.
- **The commitment of a disbursed term loan is its outstanding principal.** There is no undrawn part.
- **Default is lending's stage 3 as recorded for that very day**, not the latest stage. A loan paid out on
  the day itself is not in default; lending assesses once a day and never afterwards.
- **A loan rescheduled before the capture is unresolved**, because the book then shows the new schedule.
- **An unresolved loan counts towards the debtor's threshold** when its commitment is known. When it is not,
  the debtor's other instruments below the threshold are unresolved too, not excluded.
- **Months before the facts were complete are refused.**
- **The EUR value uses the CNB fixing** of the last Czech working day on or before the date.
- **Nothing is filled in.** A loan that lacks a value is neither reported nor excluded; the return lists it
  and its `loanCoverage.status` is `INCOMPLETE`.

Not covered: the ECB euro reference rate, which the ECB's guidance names and the platform does not ingest;
accrued and past-due interest in the outstanding amount, the position of a loan that left the
book before the capture, and the CNB transmission.

## Compliance impact

- PCI DSS: not applicable (no card PAN data; debtor/exposure reference data only).
- DORA:    in scope as a reporting system — covered by the platform's existing ICT controls.
- GDPR:    legal-entity scope means natural-person debtors are *excluded* from the feed by design;
           any counterparty reference data inherits the analytics layer's erasure/WORM controls.
- PSD2:    not applicable.
- CNB:     **AnaCredit** under Reg. (EU) 2016/867 (ECB/2016/13), collected by ČNB; zákon č. 6/1993
           Sb. o ČNB. This service is the granular credit-dataset producer; transmission channel is
           a v1 non-goal.

## References

- Regulation (EU) 2016/867 of the ECB of 18 May 2016 on the collection of granular credit and
  credit-risk data (ECB/2016/13) — "AnaCredit Regulation".
- ECB AnaCredit Reporting Manual, Parts I–III (instrument, financial, counterparty datasets;
  €25 000 reporting threshold; legal-entity scope; reference-date semantics).
- ADR-0022 / ADR-0023 — analytics sink and its regulatory hardening (why this is *not* in the sink).
- ADR-0024 / ADR-0028 — multi-currency account (overdraft credit) and the lending bounded context.
- ADR-0030 — money-path gate (why a derive-only reporting feed sits outside it).
