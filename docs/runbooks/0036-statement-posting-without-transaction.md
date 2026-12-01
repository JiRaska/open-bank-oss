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

