# Partial owner-side extracts

These queries project three inputs for the existing [capture contract](../README.md).
They use PostgreSQL in a read-only transaction and require separately authorized
read-only sessions owned by Statement, Billing and Interest. Use the existing
managed connection process for the correct database and schema. This directory
contains no connection handles or credentials.

For a separately authorized Ledger read, see the [journal evidence export](ledger-journal-evidence.md).

Use a private working directory outside the repository. Open outputs with
owner-only permissions (umask 077), and execute psql with `-X -qAt --set=ON_ERROR_STOP=1`.
Pipe only the query output into the private file. The outer caller must apply its
owner-approved capture deadline across calls and discard the output if psql
fails, times out or is interrupted. Never copy identifier-bearing output or
parameter files into the repo, terminal logs, job artifacts, or tickets.

- **Statement registry.** Use one psql session with a hard outer deadline of
  at most two minutes and at most 20 pages. Start
  `BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;`, then set local
  `statement_timeout` to 10 seconds, `lock_timeout` to two seconds and
  `idle_in_transaction_session_timeout` to 20 seconds. Set `after_account_id`
  to the empty string for the first page. Execute `statement-registry.sql`
  in that session for each page, setting the input to the preceding
  `nextAfterAccountId`. End the session with `ROLLBACK`.
  Each page returns up to 1,000 account IDs. Keep pages only if their
  snapshot fingerprints agree, they start at the empty cursor, each
  request cursor matches the preceding response, IDs are strictly ordered
  and distinct, and the final status is `REGISTRY_SNAPSHOT_END`. Matching
  fingerprints help audit the continuation; they carry no external authority.
  Any remaining cursor when the cap or deadline is reached means incomplete.
  The extract always reports `inventoryComplete: false`. Reconcile the local
  CDC population and lag with scope owners, confirm viable accounts and ACTIVE
  pockets using Account reads, and separately attest completeness. The registry
  exposes neither holder information nor evidence of retired pockets.
- **Billing receipt.** Prepare an owner-only psql parameter file for exactly
  one prequalified journal, using local `\set` values named `account_id`,
  `journal_id`, `currency`, `ledger_entry_date`, `window_from` and `window_to`.
  Load that parameter file before `billing-assessed-receipt.sql` in the same
  psql invocation. Obtain the entry date from the matching Ledger journal and
  use the capture window; a Billing dispatch timestamp is not an accounting
  entry date. The lookup binds the indexed account ID with exact currency and
  journal ID, takes at most two matches, and emits no receipts if missing,
  out of window, or ambiguous. Only append `producerReceipts` to an existing
  capture when status is `RECEIPT_EXTRACTED`. Retain the private source output;
  the digest is lowercase SHA-256 of PostgreSQL's UTF-8 compact projected facts
  as rendered by `jsonb::text` in that database. Retain the whole capture's
  separate owner receipt, including execution and snapshot provenance.
  Amounts remain exact JSON numbers. Posting state, waiver and reversal
  journal ID are retained for the validator to disqualify unsuitable rows.

- **Interest receipt.** Use the same private parameter format as Billing and
  invoke `interest-capitalization-receipt.sql` with the Interest owner. The query
  binds the indexed account ID with exact currency and Ledger journal ID and
  requires the independently captured Ledger entry date to fall in the window.
  The capitalization period describes the accrued interest. The stored
  `capitalized_amount` is the net amount posted for the customer, and the query
  omits the gross accrual and tax fields. It takes at most two matches and
  emits no receipt for missing, out-of-window or ambiguous evidence. Append
  the receipt only on `RECEIPT_EXTRACTED` and retain the same source digest and
  owner provenance as for Billing.

These partial extracts provide supporting evidence for the separately authorized backfill. Missing receipts or
incomplete registry evidence must stay incomplete. The capture still requires
normal diagnostic HTTP collection and independent source-owner confirmation.

The opt-in synthetic contract test uses the tracked Statement, Billing and Interest
migrations, a cached pinned PostgreSQL image and no published port.

```sh
python3 scripts/statements/owner-export/test_fixture.py
```
