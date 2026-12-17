# Statement: a posting without a customer-facing transaction

Alerts `StatementPostingWithoutTransaction` and `StatementUnbackedPostingCheckIncomplete` (#17802).
Statement entries come from transaction-service `COMPLETED` transactions; the closing balance comes
from balance-service (ADR-0035). A ledger posting to a pocket with no `COMPLETED` transaction in
that pocket's currency can never appear on the statement, so every period from then on fails
reconciliation. The daily sweep (`openbank.statement.unbacked-posting-check.*`) reports how many
such postings it found per currency.

1. Find the postings: statement-service WARN log `posting without a customer-facing transaction`
   (account, currency, journal, transaction, entry date, delta).
2. Identify the producer from the journal in ledger-service. Known producers are interest
   capitalization, billing fees, and the other-currency leg of an exchange.
3. Fix the producer so that it records the transaction. **Do not edit the ledger or balance-service
   rows**: the close control was right, and the record that is missing is the transaction.
4. `StatementUnbackedPostingCheckIncomplete` means some pockets could not be read (balance-service
   posting read, transaction-service read, or a posting missing a field). Those pockets are
   unverified, not clean. Look for the WARN log `unbacked-posting check`.

Postings are checked up to today minus 3 days and transactions up to today (two days' grace for a
late completion). Liveness is recorded only when at least one pocket was read and none failed.
A posting whose transaction is booked more than 3 days before its ledger entry date is also
reported. That is a deliberate false positive: it is visible and cheap, whereas a wider window could
hide a real orphan.

Alert clearing is not the same as the orphan being fixed: the sweep reads postings only inside a 35-day
lookback, so once a posting ages out of that window the gauge returns to 0 and the alert resolves while the
posting is still unbacked. Confirm the producer fix and the statement close, not just a green alert.
The gauges live in pod memory and a restarted pod publishes nothing until its first sweep (up to a day), so
both alerts read `last_over_time(...[26h])` and keep firing across a restart; a completed sweep that finds
nothing publishes 0 and resolves them at once. statement-service runs one replica today; with more, each pod
sweeps independently (N times the read load) and the alerts take the freshest series, so the value stays correct.

## Historical classification (#17825)

The daily sweep supplies the candidate list. For historical periods, use a fixed date range and record
the pocket and page coverage from the same sweep before reviewing any candidate. An unreadable pocket,
missing lookup, or range mismatch makes the evidence incomplete. The normal schedule has a 35-day
look-back and does not produce a historical export. A global Transaction lookup is required because
the sweep only matches completed transactions from that pocket and currency within its padded dates.
An existing FX conversion belongs in the FX representation repair. Other existing or ambiguous
transaction IDs require review.

Exclude Ledger journals marked `synthetic=true`: that trusted canary taint is outside the real-customer
historical population. A missing synthetic flag makes the evidence incomplete. An eligible fee or
interest candidate needs a posted Ledger journal with matching identifiers, entry
date, customer pocket, currency, direction and absolute amount. Its authenticated journal origin must
match the named owner. Origin-less journals and possible billing reversals without a verified original
journal link stay with the owner for review. The owner also supplies the customer-facing description.
Keep private per-journal evidence with the authorized reviewers and publish aggregate counts only.

Run the fixture from the repository root to verify the classification contract using synthetic data.
It reads no files or services and prints only counts.

```sh
python3 openbank-statement-service/src/test/scripts/historical_close_classification_fixture.py
```

The fixture confirms the decision cases. A complete historical read, independent authorization for
origin-less journals, owner apply and a reconciled period-close catch-up remain separate evidence.
