# openbank-factoring-service

Sandbox proof of concept on synthetic data. It posts to the ledger but moves no money.

## Deployment

The manifests are in `openbank-infra/gitops/components/factoring`, but there is deliberately no file for
them in `gitops/apps`, so Argo CD does not apply them. The running sandbox pods were deployed by hand and
keep an older image. #19283 tracks the adoption. Temporal namespace `openbank-factoring` and the frontend
ingress for `factoring-service` are already in Git. The factoring grants already exist: `ledger.create`
and `ledger.read` in `ledger_rest_ext.rego`, and `transaction.record` in `transaction_rest_ext.rego`.
This slice keeps `openbank-factoring-service` off `rules.yaml: money_path_services`. Before adoption:

- Store the current Keycloak client secret under the key named in `external-secret-oidc.yaml` and compare the
  two values. Otherwise the ExternalSecret fails or replaces a working secret.
- Scale the database to two instances before the manifests merge. Merging makes the alert rules expect two, and
  the critical alert for a degraded database cluster fires while the sandbox runs one.
- Configure and prove a database backup.
- Delete the hand-made PodMonitor `factoring-service` when the manifests merge. From then on the fleet monitor
  covers the namespace, and both together count every request twice.
- Scale the old deployment to zero before the first rollout. V3 makes `invoice_key` mandatory and adds operation
  kinds, and the old version can neither write the first nor read the second.
- On a new cluster create the namespace first. The admin-ui manifests bind a role in it.
- Apply `networkpolicy-factoring-egress.yaml` together with the new version. The hand-made policy in the cluster allows
  ledger and transaction-service only on plain HTTP, and this version calls both over mTLS on 8443. It also needs the
  `factoring-internal-tls` certificate mounted, so do not roll it onto the hand-made deployment.
- Merge the pull request in which auto-deploy replaces the placeholder pin with a build from `main`.

## Accounting rules

- A posted journal cannot be taken back. Accept a command only if its completion cannot fail: the
  receivable is FUNDED and has no unfinished operation, checked under its row lock.
- The receivable changes when the journal exists, not when the command is accepted.
- Read the operation through `lockAccounting` before changing it. A plain read in the same session
  returns the old row, so two overlapping attempts could apply one journal twice.
- Recourse is off (`openbank.factoring.recourse.enabled`). Enable it only once transaction-service
  and ledger-service both allow factoring a DEBIT on the seller account.
- Every journal call carries `x-openbank-synthetic: true`. The ledger honours it only for a principal listed in
  its `OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS`, so factoring's service account must stay there.

## Failed accounting operation

`GET /api/v1/factoring/receivables/{id}/events` shows an `ACCOUNTING_FAILED` event with the operation id
and the reason, for example `LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED`. Fix the cause first (closed accounting day, refused record-only binding). Then a human
operator calls `POST /api/v1/factoring/accounting-operations/{id}/retry`, which finishes the same journal
under the same idempotency key. Until then the receivable accepts no cash, credit note or recourse.
Never edit the operation in the database.
