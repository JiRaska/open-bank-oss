# 04 — Data

PostgreSQL database `openbank_factoring`, managed by Flyway. Events are append-only, enforced by a database trigger.

## Rollback

| Migration | How to undo it |
|---|---|
| V1 | Stop the service and drop the `factoring_*` tables. This deletes all factoring data; posted ledger journals stay. |
| V2 | See the note in the file. |
| V3 | See the note in the file. Once a credit note, recourse or reserve release is stored, roll forward instead. |

V1 ran in the sandbox before its source was in Git, so its text must not change. Flyway would refuse to start the service.
