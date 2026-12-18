# openbank-factoring-service

Sandbox proof of concept on synthetic data. It posts to the ledger but moves no money.

## Deployment

The sandbox runs this service in the `factoring` namespace, but its manifests are not yet in
`openbank-infra/gitops/`. Argo CD does not reconcile it and a merge does not change the running pods.
The generated runbook (`docs/runbooks/svc-factoring.md`) reads only gitops, so it says the service has
never run; this file is right. #19283 tracks bringing the manifests into Git.

## Accounting rules

- A posted journal cannot be taken back. Accept a command only if its completion cannot fail: the
  receivable is FUNDED and has no unfinished operation, checked under its row lock.
- The receivable changes when the journal exists, not when the command is accepted.
- Read the operation through `lockAccounting` before changing it. A plain read in the same session
  returns the old row, so two overlapping attempts could apply one journal twice.
- Recourse is off (`openbank.factoring.recourse.enabled`). Enable it only once transaction-service may
  record a DEBIT on the seller account for factoring.

## Failed accounting operation

`GET /api/v1/factoring/receivables/{id}/events` shows an `ACCOUNTING_FAILED` event with the operation id
and the reason. Fix the cause first (closed accounting day, refused record-only binding). Then a human
operator calls `POST /api/v1/factoring/accounting-operations/{id}/retry`, which finishes the same journal
under the same idempotency key. Until then the receivable accepts no cash, credit note or recourse.
Never edit the operation in the database.
