---
date: 2026-12-01
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [statements, transactions, ledger, interest]
summary: "A service that posts a customer-pocket journal itself must record it in transaction-service through a ledger-verified, record-only operation keyed by the journal's transactionId, so ADR-0035 statements list every posting."
---

# ADR-0392 — Postings made outside transaction-service are recorded there as record-only transactions

## Context

ADR-0035 decided that statement entries come from transaction-service's COMPLETED transactions
and that balance-service's booked balance is the independent, fail-closed control; it rejected
"generate from the ledger GL". ADR-0039 made the ledger the golden source and balance-service its
projection. Neither covers money that reaches a customer pocket **without** passing through
transaction-service: ADR-0143 has billing-service post fee journals directly, and
interest-service posts capitalization journals directly (`RestLedgerPostingAdapter`). This ADR is
needed because ADR-0035's premise — every booked entry has a transaction — is false for those
producers, and nothing decides how they become statement entries.

Measured in #17802 (2026-12-01 period close): 10 CZK pockets failed reconciliation. The delta
equals, to the cent, 20 ledger postings with no COMPLETED transaction in the pocket currency:
14 interest capitalizations, 2 billing fees, and 4 CZK legs of cross-currency exchanges whose
transaction row exists only in EUR. The control worked — it refused statements that omit interest
and fees. A proposal to source entries from ledger postings (#17812) was closed after design
review: with entries and closing balance both derived from `ledger_projection_event` the
reconciliation becomes nearly tautological and stops catching exactly this class.

transaction-service has no way to record a transaction without posting:
`POST /api/v1/transactions` posts to the ledger itself, so calling it from interest or billing
would double-book. Both producers already mint a deterministic journal `transactionId`
(`CapitalizationJournalFactory`, `BillingJournalFactory`: a name-based UUID of their idempotency
key), which is also the id balance-service projects per posting.

## Decision

We will add a **record-only** operation to transaction-service and require every service that
posts a customer-pocket journal itself to call it.

1. **Record-only, never posting.** transaction-service creates a COMPLETED transaction for a
   journal that already exists. It calls no posting path; a test asserts zero journal POSTs.
2. **Keyed by the journal's `transactionId`.** The new row takes that id. A replay returns the
   existing row; a replay with a different account, currency, amount or direction is a conflict.
   This is the same id the postings-without-transaction check (#17819) matches on.
3. **Ledger-verified.** Before writing, transaction-service reads the journal back from
   ledger-service and requires that it exists and that its customer-pocket line matches. A
   record-only call can therefore never create a transaction for money that did not move.
4. **Dated by the journal.** Booking and value date come from the journal entry, not the call,
   so a late record lands in the period the posting belongs to.
5. **The producer owns the description.** Interest and billing know what the posting means to
   the customer; they send type and description. transaction-service does not invent them.
6. **At least once from the producer's outbox** (ADR-0003). The record-only call is an outbox
   command written in the same transaction as the producer's journal receipt, so a crash between
   posting and recording is retried rather than lost.
7. **Authorization.** The operation has its own action, granted to the named producer service
   accounts only — not to the shared M2M client (ADR-0223's matrix-grant caution applies).
8. **FX is a representation fix, not a record.** A cross-currency exchange already has a
   transaction; transaction-service makes it listable from both pockets with each pocket's leg
   amount (#17824). No record-only call for FX legs.
9. **Backfill uses the same operation.** The historical unbacked postings are recorded through
   record-only, driven by the #17819 list, dry run first, then an owner-run idempotent apply
   (#17825).

ADR-0035 is unchanged: entries still come from transaction-service, and balance-service stays
the independent control.

## Alternatives considered

- **(A) Record-only operation in transaction-service (chosen).** Pros: no double-booking (it
  never posts); idempotent on an id producers already mint; producers keep their GL logic,
  their idempotency and their ADR-0342 day-close participation; the control stays independent,
  because a transaction exists only if a producer asserted it and the ledger confirmed it. Cons:
  every direct poster must remember the call — mitigated by the static gate and the runtime check.
- **(B) transaction-service as the single posting entry point.** Interest and billing stop posting
  and ask transaction-service to post. Pros: one seam, no pairing to forget. Cons: transaction-
  service would have to carry interest's withholding-tax legs and billing's fee-income GL lines,
  or expose a generic "post this journal" API that makes it a pass-through; it moves the journal
  idempotency key and close participation out of the services that own them; and the cutover is
  itself a double-booking risk. transaction-service is also under two deploy holds (#13231,
  #13888). Rejected as the larger change with more money-path risk for the same statement result.
- **(C) transaction-service consumes `journal.posted` and materialises missing transactions.**
  Pros: covers future producers and backfill automatically. Cons: transactions become a
  projection of the ledger, so statement entries and the closing balance derive from the same
  postings again — the tautology #17812 was closed for; the event has no customer description;
  and transaction-service would need to classify which postings are "customer-facing". Rejected.
- **(D) Amend ADR-0035 to take entries from the ledger.** Rejected by the #17812 design review
  and by ADR-0035's own "generate from the ledger GL" row: it removes the control rather than
  satisfying it.
- **(E) Do nothing; let the close fail.** The control keeps refusing statements, which is safe
  but means interest-bearing and fee-charged pockets never get a statement. Rejected.

## Consequences

**Positive**
- Every customer-pocket posting has a transaction, so period close reconciles without weakening
  the control.
- Missing pairings surface within a day (#17819), not as an unexplained delta at month end.

**Negative**
- Each direct poster carries an extra outbox command and client.
- Between posting and recording there is a short window where the balance moved and no
  transaction exists; a close that runs inside it fails closed and retries on the next run.

**Neutral**
- Postings that never touch a customer pocket (treasury, clearing, settlement, risk-engine GL-only
  journals) are unaffected; the gate makes each module declare which side it is on.

**Enforcement.** Runtime: the #17819 postings-without-transaction sweep and its
`StatementPostingWithoutTransaction` alert (advisory until routed). Static: a new
`check-pocket-posting-record-only.py` (#17826) — every module whose `src/main` calls the ledger
journal POST must declare `customer_pocket: false` with a reason or `record_only: true`, and a
`record_only` module must call the record-only client. Advisory first with a
`target_enforce_date` (ADR-0144). The static gate cannot see a wrong `customer_pocket: false`
declaration; the runtime check is what catches that.

### Delivery check

```
# 1. The operation exists in transaction-service's contract (expect one match):
grep -n 'record-only\|recordOnly' openbank-transaction-service/src/main/resources/openapi.yaml
# 2. Both producers call it (expect a match in each):
git grep -l 'RecordOnly' -- openbank-interest-service/src/main openbank-billing-service/src/main
# 3. The static gate is registered (expect an entry):
grep -n 'pocket-posting-record-only' .github/gates/gates.yaml
# 4. Runtime, after deployment (expect 0 for every currency):
#    openbank_statement_unbacked_postings
```

Not delivered if any of 1–3 prints nothing, or 4 stays above zero for postings dated after the
producers deployed.

## Compliance impact

- PCI DSS: not applicable — no card data is involved.
- DORA: not applicable — no ICT risk or resilience obligation is decided here.
- GDPR: not applicable — no new personal data; the transaction carries the same account and
  amount the ledger already holds.
- PSD2: statements must list every booked movement of the account; this decision is what makes
  interest and fee postings appear on them.
- CNB: not applicable — no supervisory return changes.

Money-path threat models to update with the implementation: transaction-service (a new write
path that must not post and must refuse unverified journals), interest-service and
billing-service (a new outbound call and its authorization) —
`docs/threat-models/openbank-transaction-service.md`, `openbank-interest-service.md`,
`openbank-billing-service.md`.

## References

- #17802 (measurement), #17812 (closed: ledger-sourced entries), #17815, #17818, #17819
- Implementation: #17821 (transaction record-only), #17822 (interest), #17823 (billing),
  #17824 (FX legs), #17825 (backfill), #17826 (gate)
- ADR-0003, ADR-0035, ADR-0039, ADR-0143, ADR-0144, ADR-0223, ADR-0342
