# 04 — Data

PostgreSQL database `openbank_factoring`, managed by Flyway. Events are append-only, enforced by a database trigger.

## Accounting recovery

Accounting operations retain a stable idempotency key and transaction identity across retries. A
transport error or timeout does not establish whether the external posting committed. If a later
attempt receives a final refusal, `FAILED` means automation stopped for operator reconciliation;
a missing `journal_id` is not proof of no posting. For example, a ledger commit whose response
was lost can be followed by a 403 after a binding change. Reconcile the original transaction and
journal before retrying with the same operation. An existing journal reference is retained for
record-only recovery. Do not select another key or accounting date on the assumption that a final
response means the original posting was absent.

Only pending or posted operations can resume through recovery signals. Replaying a previous
operator retry key after the operation has stopped again does not restart a failed operation.
A new explicit operator retry is required. This protects activities that observe the stopped state
before making a remote call; an in-flight call that started before the failure may still commit.
A late matching ledger success records its journal reference while keeping the operation FAILED.
Completion requires that persisted journal reference and, for customer projection, the original
transaction identity returned by record-only. An explicit retry is still needed before the
stopped operation can complete. Reconcile before retrying such an operation. Recovery signals
that fail also back off so older
failed dispatches do not block healthy operations behind them.

## Rollback

| Migration | How to undo it |
|---|---|
| V1 | Stop the service and drop the whole `openbank_factoring` database, including the Flyway history and the trigger function. If only the tables are dropped, Flyway treats V1 as applied and does not recreate them. This deletes all factoring data; posted ledger journals stay. |
| V2 | See the note in the file. |
| V3 | See the note in the file. Once a credit note, recourse or reserve release is stored, roll forward instead. |
| V10 | Its own note says to drop `factoring_party_links` before the importer is enabled. Once V12 is applied, `factoring_assignment_reviews` references that table, so keep it and roll the reader back only. |
| V12 | Stop the writer. Retain assignment reviews, decisions and withdrawals. Do not drop the table to undo a grant; a missing row is not a grant. |

## Assignment reviews

`factoring_assignment_reviews` keeps one immutable proposal for one document and ceremony. The
database refuses a maker who is also a signer, a checker who is the maker or a signer, and any
delete or truncate. An executed row may later record one withdrawal with the account, person and
coded reason. Each proposal, decision and withdrawal appends a `factoring_events` row in the same
transaction. Apply V10 before V12.

V1 ran in the sandbox before its source was in Git, so its text must not change. Flyway would refuse to start the service.
