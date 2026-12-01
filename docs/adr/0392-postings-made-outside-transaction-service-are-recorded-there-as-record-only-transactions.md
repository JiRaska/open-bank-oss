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
interest-service posts capitalization journals directly (`RestLedgerPostingAdapter`), and
settlement-service books GL 2100 journals with the payer and payee pockets as `subAccountId`
and `transactionId = settlementId`, again with no transaction (#17830; zero live settlements
today, so no historical gap from it). This ADR is
needed because ADR-0035's premise — every booked entry has a transaction — is false for those
producers, and nothing decides how they become statement entries.

Measured in #17802 (2026-12-01 01:30Z period close): 46 failure rows, not 46 pockets. 32 rows are
RECONCILIATION across 10 distinct CZK pockets (each open month retried); 14 rows are UPSTREAM —
14 foreign-currency pockets that never posted and so have no balance row (404). The UPSTREAM rows
are **out of scope** here; #17815 closes a never-posted pocket at zero. For the 10 reconciliation
pockets the delta equals, to the cent, 20 ledger postings with no COMPLETED transaction in the pocket currency:
14 interest capitalizations, 2 billing fees, and 4 CZK legs of cross-currency exchanges whose
transaction row exists only in EUR. The control worked — it refused statements that omit interest
and fees. A proposal to source entries from ledger postings (#17812) was closed after design
review: with entries and closing balance both derived from `ledger_projection_event` the
reconciliation becomes nearly tautological and stops catching exactly this class.

transaction-service has no way to record a transaction without posting:
`POST /api/v1/transactions` posts to the ledger itself, so calling it from interest, billing or settlement
would double-book. All three producers already mint a deterministic journal `transactionId`
(`CapitalizationJournalFactory`, `BillingJournalFactory`, `SettlementService`: a name-based UUID of their idempotency
key), which is also the id balance-service projects per posting.

## Decision

We will add a **record-only** operation to transaction-service and require every service that
posts a customer-pocket journal itself to call it.

1. **Record-only, never posting.** transaction-service creates a COMPLETED transaction for a
   journal that already exists. It calls no posting path; a test asserts zero journal POSTs.
2. **Unique on (producer, `transactionId`); producers keep their id derivation.** The new row
   takes the journal's `transactionId`. Producers do **not** change how they derive it: a
   renumbering would give the same idempotency key a different id across a deploy boundary, the
   ledger's `transactionId` idempotency would not recognise a replay spanning that boundary, and
   the journal could post twice. Stated honestly, those ids are name-based v3 (MD5) hashes of
   each producer's idempotency key (`UUID.nameUUIDFromBytes`): interest hashes
   `interest-capitalization-{account}-{product}-{periodTo}` (`CapitalizationJournalFactory`),
   billing hashes its fee key (`BillingJournalFactory`; reversals use `fee-reversal-...`), and
   settlement uses `settlementId = nameUUIDFromBytes("settlement:" + idempotencyKey)`
   (`SettlementService`). Separation between producers is by key-prefix convention only.
   What makes a cross-producer collision harmless is transaction-service: uniqueness is enforced
   on the composite (producer, `transactionId`), and the producer is the **authenticated machine
   identity** of the caller, never a request field. A replay from the same producer with
   identical facts returns the existing row; the same producer with different account, currency,
   amount or direction is a conflict; the same `transactionId` from a different producer is a
   409 conflict counted in `openbank_record_only_failures_total{reason="producer_conflict"}` —
   never an overwrite. This is the same id the postings-without-transaction check (#17819)
   matches on.
3. **Ledger-verified by journal id.** The producer sends both `journalId` (from its posting
   receipt) and `transactionId`. transaction-service reads `GET /api/v1/journals/{journalId}`
   (`getJournal`). Ledger also offers `GET /api/v1/journals/transaction/{transactionId}`
   (`getJournalsByTransaction`), but it returns an array — a transaction can own several entries,
   reversals included — so the single-entry read is chosen: it names exactly one unambiguous
   entry, and the `transactionId` is then matched on it. The checks: the entry's
   `transactionId` (an entry-level field of `JournalEntryResponse`, not per line) equals the one
   sent; and the entry has a line whose `subAccountId` is the customer pocket, whose `side` is the
   direction sent, and whose `amount` in `currencyCode` (not `baseAmount`) equals the amount and
   currency sent. A record-only call can therefore never create a transaction for money that did
   not move.
3a. **Failure semantics, no infinite retry.** Ledger `404` or `5xx` (journal not yet visible, or
   ledger unavailable) is retryable: the producer's outbox retries with exponential backoff up to
   a capped attempt count, then dead-letters. A **mismatch** (journal found, facts differ) or a
   producer conflict is terminal at once: dead-letter, no retry. Both paths increment
   `openbank_record_only_failures_total{producer,reason}` and alert on any increase; the
   unrecorded posting also stays visible to the #17819 sweep.
4. **Dated by the journal.** Booking and value date come from the journal entry, not the call,
   so a late record lands in the period the posting belongs to.
5. **The producer owns the description.** Interest, billing and settlement know what the posting means to
   the customer; they send type and description. transaction-service does not invent them.
6. **At least once from the producer's outbox** (ADR-0003). The record-only call is an outbox
   command written in the same transaction as the producer's journal receipt, so a crash between
   posting and recording is retried rather than lost. In phase 2 (item 10) the reserve step comes
   first: a synchronous reserve call before the journal POST, so a failed reserve means nothing
   was posted; the completing record-only call stays the outbox command described here.
7. **Authorization.** The operation has its own action, granted to the named producer service
   accounts only (interest, billing and settlement) — not to the shared M2M client (ADR-0223's matrix-grant caution applies).
8. **FX is a representation fix, not a record.** A cross-currency exchange already has a
   transaction; transaction-service makes it listable from both pockets with each pocket's leg
   amount (#17824). No record-only call for FX legs. Invariant: each leg's amount is taken from
   that pocket's journal line, never recomputed from the rate; the leg's currency equals the
   pocket currency; the sign is per pocket (debit on the sell pocket, credit on the buy pocket).
9. **Backfill uses the same operation.** The historical unbacked postings are recorded through
   record-only, driven by the #17819 list, dry run first, then an owner-run idempotent apply
   (#17825).

10. **Phase 2: the ledger refuses an unreserved customer-pocket journal (#17842).** Once phase 1
    has shipped, a journal with a line on GL 2100–2103 carrying a `subAccountId` is accepted only
    if transaction-service has already **reserved** (producer, `transactionId`). Order: the
    producer reserves, posts to the ledger, then completes the record-only call. The ledger checks a
    local projection of reservations fed from transaction-service's outbox, **not** a synchronous
    call. Ledger's posting path has no outbound call today, and transaction-service itself posts to
    the ledger, so a synchronous check would create a call cycle and make every money-path posting
    depend on transaction-service being up. A posting that races ahead of the projection gets a
    retryable refusal, handled by the same capped backoff and dead-letter queue as item 3a, and
    counted in `openbank_record_only_failures_total{reason="unreserved"}`. A reservation whose
    posting never succeeds expires: a sweep in transaction-service cancels reservations with no
    completing record after a bounded age and counts them. The #17819 sweep ignores open
    reservations, because it compares postings to COMPLETED transactions. It rolls out in warn mode
    first (`openbank_ledger_unreserved_pocket_postings_total`, no refusal, at least 14 days at
    zero), then in reject mode behind a flag. Reject mode may be turned on only once an alert
    exists on the reservation projection's lag (transaction-service outbox backlog to ledger
    projection), so a backlog shows up as a lag alert and not as a wall of refused postings. Reject mode replaces the static gate. ledger-service is
    not under deploy_holds; the producers are, so phase 2's producer side follows their holds.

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
  Pros: covers future producers and backfill automatically. Cons: it is not tautological in
  itself — transaction-service would still hold its own rows — but it loses the property that a
  producer *asserted* the posting: every posting would get a transaction whether or not anyone
  meant it to be customer-facing, so an unexpected posting is silently explained instead of
  flagged. The event carries no customer description, and transaction-service would have to
  classify which postings are customer-facing, a judgement owned by the producers. Rejected.
- **(D) Amend ADR-0035 to take entries from the ledger.** Rejected by the #17812 design review
  and by ADR-0035's own "generate from the ledger GL" row: it removes the control rather than
  satisfying it.
- **(F) "B-lite" alone: the ledger refuses unbacked customer-pocket journals, with no phase 1.**
  Pros: one enforcement point at the only place every posting passes, which makes the defect
  impossible instead of detected, and leaves the control independent. Cons: it cannot stand
  alone. The ledger needs something to check against, and that is a reservation in
  transaction-service: the same producer-asserted, composite-keyed record as (A), plus a
  pre-posting state. Done as a synchronous check, it would put transaction-service on the
  availability path of every ledger posting, including transaction-service's own (a cycle), and
  add a network round trip to each one. Turned on in reject mode before producers reserve, it
  would stop interest, billing and settlement from posting at all. **Adopted as phase 2** (item 10)
  on top of (A): projection-based (no synchronous coupling), warn mode first, reject later.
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
- Postings that never touch a customer pocket (treasury, clearing, risk-engine GL-only
  journals) are unaffected; the gate makes each module declare which side it is on.

**Enforcement (phase 1, interim).** Runtime: the #17819 postings-without-transaction sweep and its
`StatementPostingWithoutTransaction` alert (advisory until routed). Static: a new
`check-pocket-posting-record-only.py` (#17826) — every module whose `src/main` calls the ledger
journal POST must declare `customer_pocket: false` with a reason or `record_only: true`, and a
`record_only` module must call the record-only client. Advisory first with a
`target_enforce_date` (ADR-0144). The static gate cannot see a wrong `customer_pocket: false`
declaration by itself, so it is closed twice: the gate cross-checks each `customer_pocket: false`
module's journal factories for customer-pocket ledger account types (the deposit sub-ledger
accounts) and fails on a hit; and the runtime alert is routed to on-call by **2027-01-31**,
tracked in #17826 as a release condition of the gate graduating. The static gate (#17826, and the
duplicate #17834) is **interim**: once phase 2 is in reject mode, the ledger refusal is the
preventive control and the static gate is retired.

### Delivery check

```
# 1. The operation exists in transaction-service's contract (expect one match):
grep -n 'record-only\|recordOnly' openbank-transaction-service/src/main/resources/openapi.yaml
# 2. All three producers have the client class (expect one file in each module):
git grep -lE '(class|interface) RecordOnlyTransactionClient\b' -- \
  openbank-interest-service/src/main openbank-billing-service/src/main \
  openbank-settlement-service/src/main
# 3. The static gate is registered (expect an entry):
grep -n 'pocket-posting-record-only' .github/gates/gates.yaml
```

4. **Runtime** (step 4 of the check), run no earlier than 36 h after the later of the interest and billing deployments
   (the sweep looks back 35 days, so read the change, not the level):
   `max_over_time(openbank_statement_unbacked_postings[24h]) - max_over_time(openbank_statement_unbacked_postings[24h] offset 7d) <= 0`
   for every `currency`, and `sum(increase(openbank_record_only_failures_total[7d])) == 0`.

5. **Phase 2** (#17842): `git grep -n 'unreserved_pocket_postings' -- openbank-ledger-service/src/main`
   prints a match, and after reject mode is on,
   `sum(increase(openbank_ledger_unreserved_pocket_postings_total[7d])) == 0`, and a ledger test
   shows that a pocket journal with no reservation is refused in reject mode (the negative case).

Not delivered if any of 1–3 prints nothing, or 4 is false. Phase 2 is not delivered until 5 holds.

## Compliance impact

- PCI DSS: not applicable — no card data is involved.
- DORA: not applicable — no ICT risk or resilience obligation is decided here.
- GDPR: not applicable — no new personal data; the transaction carries the same account and
  amount the ledger already holds.
- PSD2: statements must list every booked movement of the account; this decision is what makes
  interest and fee postings appear on them.
- CNB: not applicable — no supervisory return changes.

Money-path threat models to update with the implementation: transaction-service (a new write
path that must not post and must refuse unverified journals), interest-service,
billing-service and settlement-service (a new outbound call and its authorization), and in
phase 2 ledger-service (a new refusal path) —
`docs/threat-models/openbank-transaction-service.md`, `openbank-interest-service.md`,
`openbank-billing-service.md`, `openbank-settlement-service.md`, `openbank-ledger-service.md`.

## References

- #17802 (measurement), #17812 (closed: ledger-sourced entries), #17815, #17818, #17819
- Implementation: #17821 (transaction record-only), #17822 (interest), #17823 (billing),
  #17824 (FX legs), #17825 (backfill), #17826 / #17834 (interim static gate), #17837 (settlement), #17842 (phase 2 ledger refusal)
- ADR-0003, ADR-0035, ADR-0039, ADR-0143, ADR-0144, ADR-0223, ADR-0342
