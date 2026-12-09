---
date: 2026-12-01
decision-status: proposed
delivery-status: partial
followup: "#17822, #17823, #17826, #17837, #17825 — producer wiring, static gate, settlement, backfill/runtime evidence and journal-origin rollout remain"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [statements, transactions, ledger, interest]
summary: "A service that posts a customer-pocket journal itself must record it in transaction-service through a ledger-verified, record-only operation keyed by the journal's transactionId, so ADR-0035 statements list every posting."
---

# ADR-0392 — Postings made outside transaction-service are recorded there as record-only transactions

**Delivery audit (2026-12-08).** The transaction-service record-only operation, ledger-origin verification, authorization, alerts and tests are implemented. Interest and billing producer clients, the static pairing gate, settlement, historical/runtime evidence and the final require-journal-origin rollout remain undelivered.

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
2. **`transactionId` unique across all producers; producers keep their id derivation.** The new row
   takes the journal's `transactionId`. Interest and billing do **not** change how they derive it
   (settlement's single-journal id needs the per-leg scheme of #17837, below): a
   renumbering would give the same idempotency key a different id across a deploy boundary, the
   ledger's `transactionId` idempotency would not recognise a replay spanning that boundary, and
   the journal could post twice. Stated honestly, those ids are name-based v3 (MD5) hashes of
   each producer's idempotency key (`UUID.nameUUIDFromBytes`): interest hashes
   `interest-capitalization-{account}-{product}-{periodTo}` (`CapitalizationJournalFactory`),
   billing hashes its fee key (`BillingJournalFactory`; reversals use `fee-reversal-...`), and
   settlement uses `settlementId = nameUUIDFromBytes("settlement:" + idempotencyKey)`
   (`SettlementService`). Separation between producers is by key-prefix convention only.
   A settlement journal carries **two** customer pockets (payer DEBIT, payee CREDIT) under one
   `transactionId`, which a single globally unique record-only id cannot hold. Settlement is
   therefore not an allowed record-only producer until #17837 defines a per-leg id scheme; the
   first implementation admits interest and billing only.
   What makes a cross-producer collision harmless is transaction-service. The implementation
   (#17821) is **stricter than a (producer, `transactionId`) key**: migration V26
   `record_only_transaction_ids` claims each record-only `transactionId` once, across every
   producer and every partition, so a concurrent cross-producer race loses at the database. The
   claim covers record-only rows only: the partitioned transaction table has a composite id
   (`id`, `bookingDate`) and cannot carry a global unique index. Overlap with transaction-service's
   own transactions is refused in the application instead (a lookup by id; an ordinary row found
   there is a 409 `fact_mismatch`), which the database does not enforce against a concurrent
   insert. Producer ids are name-based UUIDs from producer-prefixed keys, which keeps that race
   theoretical. The producer is stored immutably on the record-only row and is the **authenticated machine
   identity** of the caller, never a request field. A replay from the same producer with
   identical facts returns the existing row; the same producer with different account, currency,
   amount or direction is a 409 conflict counted with `reason="fact_mismatch"`; the same `transactionId` from a different producer is a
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
   **The journal must also belong to the caller.** Ledger exposes `origin {kind, submitter}` on
   `JournalEntryResponse` (#17855, reading the existing `origin_submitter` column). `submitter` is the
   authenticated principal that ledger stamps itself at POST time; it is not the body-supplied
   `createdBy`. Record-only requires `submitter == service-account-openbank-<producer>` for the
   authenticated producer, and otherwise refuses with 422 `journal_not_owned`, always. A
   **null** submitter (a journal posted before #17855, or by a producer that does not yet send
   `origin`) is tolerated only while `openbank.transaction.record-only.require-journal-origin=false`.
   It is then counted as `reason="journal_origin_missing"` and raises the warning alert
   `RecordOnlyJournalOriginMissing`. Once the flag is `true`, a null submitter is refused as a terminal 422
   (`RECORD_ONLY_JOURNAL_NOT_OWNED`, counted as `reason="journal_not_owned"`) — no retry, since
   the journal will never gain an origin after the fact. Interest and billing must send `origin` when
   they post; settlement will under #17837.
3a. **Failure semantics, no infinite retry.** Ledger `404` or `5xx` (journal not yet visible, or
   ledger unavailable) is retryable: the producer's outbox retries with exponential backoff up to
   a capped attempt count, then dead-letters. A **ledger mismatch** (journal found, facts differ:
   422, `reason="ledger_mismatch"`) or a 409 conflict is terminal at once: dead-letter, no retry. Both paths increment
   `openbank_record_only_failures_total{producer,reason}`; terminal reasons alert on any
   increase, retryable ones (`journal_not_found`, `journal_not_posted`, `ledger_unavailable`) only
   when they persist; the
   unrecorded posting also stays visible to the #17819 sweep. `journal_not_owned` and `type_not_allowed` (a producer recording a
   type it is not bound to) are terminal in the same way. API error codes are `RECORD_ONLY_*` values in a separate `RecordOnlyErrorCode`
   enum; the metric `reason` labels above are unchanged by that.
4. **Dated by the journal.** Booking and value date come from the journal entry, not the call,
   so a late record lands in the period the posting belongs to.
5. **The producer owns the description.** Interest and billing (and settlement once #17837 lands)
   know what the posting means to the customer; they send type and description. transaction-service does not invent them.
6. **At least once from the producer's outbox** (ADR-0003). The record-only call is an outbox
   command written in the same transaction as the producer's journal receipt, so a crash between
   posting and recording is retried rather than lost.
7. **Authorization.** The operation has its own action, granted to the named producer service
   accounts only (interest and billing; settlement joins when #17837 lands) — not to the shared M2M client (ADR-0223's matrix-grant caution applies).
8. **FX is a representation fix, not a record.** A cross-currency exchange already has a
   transaction; transaction-service makes it listable from both pockets with each pocket's leg
   amount (#17824). No record-only call for FX legs. Invariant: each leg's amount is taken from
   that pocket's journal line, never recomputed from the rate; the leg's currency equals the
   pocket currency; the sign is per pocket (debit on the sell pocket, credit on the buy pocket).
9. **Backfill uses the same operation.** The historical unbacked postings are recorded through
   record-only, driven by the #17819 list, dry run first, then an owner-run idempotent apply
   (#17825).
10. **Successor control, decided separately.** Ledger-side enforcement (reject unreserved
    customer-pocket journals) is the intended successor to the static gate; its design — reserve
    operation, sync vs async, availability coupling — is decided in a follow-up ADR, tracked in
    #17842.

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
- **(F) "B-lite": the ledger refuses customer-pocket journals with no reserved transaction.**
  Pros: one enforcement point that makes an unbacked posting impossible rather than detected.
  Cons: it needs a reserve operation in transaction-service (states, authorization) that this ADR
  does not define, and a synchronous check would put transaction-service on the availability path
  of every ledger posting, including its own. **Deferred to a follow-up ADR** (#17842), not adopted
  here; it builds on (A) rather than replacing it.
- **(E) Do nothing; let the close fail.** The control keeps refusing statements, which is safe
  but means interest-bearing and fee-charged pockets never get a statement. Rejected.

## Consequences

**Positive**
- Once the producer slices land, every customer-pocket posting has a transaction (interest and billing through #17822/#17823,
  settlement with #17837), so period close reconciles without weakening the control. The transaction-service operation alone
  does not pair any producer posting.
- Missing pairings surface within a day (#17819), not as an unexplained delta at month end.

**Negative**
- Each direct poster carries an extra outbox command and client.
- Between posting and recording there is a short window where the balance moved and no
  transaction exists; a close that runs inside it fails closed and retries on the next run.

**Neutral**
- Postings that never touch a customer pocket (treasury, clearing, risk-engine GL-only
  journals) are unaffected; the gate makes each module declare which side it is on.

**Enforcement.** Runtime: the #17819 postings-without-transaction sweep and its
`StatementPostingWithoutTransaction` alert (advisory until routed). Static: a new
`check-pocket-posting-record-only.py` (#17826) — every module whose `src/main` calls the ledger
journal POST must declare `customer_pocket: false` with a reason or `record_only: true`, and a
`record_only` module must call the record-only client. Advisory first with a
`target_enforce_date` (ADR-0144). The static gate cannot see a wrong `customer_pocket: false`
declaration by itself, so it is closed twice: the gate cross-checks each `customer_pocket: false`
module's journal factories for customer-pocket ledger account types (the deposit sub-ledger
accounts) and fails on a hit; and the runtime alert is routed to on-call by **2027-01-31**,
tracked in #17826 as a release condition of the gate graduating. The static gate (#17826; #17834 is a duplicate)
stays in place; whether a ledger-side control later replaces it is the follow-up ADR's decision.
Until #17837 lands, settlement-service is a declared gate exception tracked to #17837 (it posts
customer pockets but has no record-only path yet); the #17819 sweep and its alert cover its
postings in the meantime, so "every customer-pocket posting has a transaction" is intended to hold for interest
and billing after #17822/#17823 and for settlement only with #17837; it does not hold for those producers yet.

## Delivery check

```
# 1. The operation exists in transaction-service's contract (expect exactly one match):
grep -n '^  /api/v1/transactions/record-only:' openbank-transaction-service/src/main/resources/openapi.yaml
# 2. Both producers have the client class (expect one file in each module;
#    settlement is added to this check by #17837):
#    ([^A-Za-z0-9_]|$) instead of \b: BSD git grep -E matches nothing with \b)
git grep -lE '(class|interface) RecordOnlyTransactionClient([^A-Za-z0-9_]|$)' -- \
  openbank-interest-service/src/main openbank-billing-service/src/main
# 3. The static gate is registered (expect an entry):
grep -n 'pocket-posting-record-only' .github/gates/gates.yaml
```

4. **Runtime**, run no earlier than 36 h after the later of the interest and billing deployments
   (the sweep looks back 35 days, so read the change, not the level):
   `max_over_time(openbank_statement_unbacked_postings[24h]) - max_over_time(openbank_statement_unbacked_postings[24h] offset 7d) <= 0`
   for every `currency`, and `sum(increase(openbank_record_only_failures_total[7d])) == 0`.

5. **Negative case, cross-producer collision:** in transaction-service,
   `./gradlew :openbank-transaction-service:test --tests '*RecordOnlyTransactionProducerConflictTest'`
   passes, and that test records a `transactionId` as one producer identity, replays it as another,
   and asserts a 409, an unchanged stored row, and
   `openbank_record_only_failures_total{reason="producer_conflict"}` incremented by one.

6. **Item 1, never posts:**
   `./gradlew :openbank-transaction-service:test --tests '*RecordOnlyTransactionNeverPostsTest'`
   passes; it asserts that the ledger posting client is never invoked by the record-only path.

7. **Item 3, ledger mismatch is terminal:**
   `./gradlew :openbank-transaction-service:test --tests '*RecordOnlyTransactionLedgerMismatchTest'`
   passes; it asserts a 422 with reason `ledger_mismatch`, no row written, and
   `openbank_record_only_failures_total{reason="ledger_mismatch"}` incremented, so the producer
   dead-letters instead of retrying.

8. **Item 7, authorization:** against the transaction-service bundle
   (`openbank-infra/gitops/components/payments/transaction-opa-bundle.yaml`), materialised into the
   sidecar's directory layout (`rules-data.yaml` becomes `rules/data.yaml`), with the action
   `transaction.record`:
   ```
   opa eval -d <bundle-dir> -i <input.json> 'data.openbank.rest.allow'
   ```
   It must return `false` for `service-account-openbank-services` (the shared M2M client), for the
   customer-edge service account and for `service-account-openbank-settlement` (not granted until
   #17837), and `true` for `service-account-openbank-interest` and `service-account-openbank-billing`. Every run
   includes both a must-DENY and a must-ALLOW case.

9. **FX invariant (#17824):**
   `./gradlew :openbank-transaction-service:test --tests '*CrossCurrencyLegEntryTest'` passes; it
   asserts that each leg's amount equals its journal line amount, that its currency equals the
   pocket currency, and that the sign is per pocket.

10. **Journal ownership enforced.** After interest (#17822) and billing (#17823)
    both post journals with `origin`, ledger #17855 is deployed, and `RecordOnlyJournalOriginMissing`
    has been quiet for 7 days, set `openbank.transaction.record-only.require-journal-origin=true`
    for transaction-service (gitops). The metric cannot prove this by itself — it is incremented
    only while the flag is `false`, so zero is also what no traffic or an unflipped flag shows. Check
    by effect: (a) the deployed transaction-service config carries
    `openbank.transaction.record-only.require-journal-origin=true` (gitops value, and the running
    pod's resolved config); (b)
    `./gradlew :openbank-transaction-service:test --tests '*RecordOnlyTransactionJournalOriginTest'`
    passes, asserting that with the flag on a null origin is a terminal 422 `journal_not_owned` and
    a foreign submitter is refused whatever the flag. Not delivered while (a) is false, or while
    `sum(increase(openbank_record_only_failures_total{reason="journal_origin_missing"}[7d])) > 0`.
    Historical backfill (#17825) cannot satisfy it (old journals carry no origin) and needs its own
    separately authorized path.
    **Precondition, not a suggestion:** the flag may be set to `true` only once (a) ledger #17855 is
    *deployed*, not just merged, and (b) interest and billing send `origin`. Settlement is refused today, so it cannot block
    the flip; #17837 must send `origin` from its first record-only call. Against an older ledger
    every journal reads with a null submitter, so turning the flag on would refuse every record.

Not delivered if any of 1–3 prints nothing, 4 is false, any of 5–9 fails or does not exist, or
10 does not hold.

```bash
git grep -n '@Path("/api/v1/transactions/record-only")' -- openbank-transaction-service/src/main/kotlin/com/openbank/transaction/infrastructure/rest/RecordOnlyTransactionResource.kt  # record-only transaction endpoint
git grep -n 'RecordOnlyTransactionClient' -- openbank-interest-service/src/main openbank-billing-service/src/main  # required producer clients
git grep -n 'pocket-posting-record-only' -- .github/gates/gates.yaml  # required static record-only pairing gate
git grep -n 'require-journal-origin: true' -- openbank-infra/gitops openbank-transaction-service/src/main/resources/application.yaml  # required enforced journal-origin rollout
```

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
`openbank-billing-service.md`; `openbank-settlement-service.md` with #17837.

## References

- #17802 (measurement), #17812 (closed: ledger-sourced entries), #17815, #17818, #17819
- Implementation and follow-up: #17821 (transaction record-only, delivered), #17822 (interest, open),
  #17823 (billing, open), #17824 (FX legs), #17825 (backfill, open), #17826 / #17834 (static gate, open),
  #17837 (settlement, open), #17842 (follow-up ADR: ledger-side enforcement)
- ADR-0003, ADR-0035, ADR-0039, ADR-0143, ADR-0144, ADR-0223, ADR-0342
