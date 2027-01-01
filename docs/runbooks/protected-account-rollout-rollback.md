# Protected-account evidence rollout and rollback

## Owners and preflight

Platform owns GitOps/CNPG and image publication; IAM owns the live realm and audience mapper;
legal operations owns ISDS secrets, the protected product UUID and attestation; account and
admin-ui owners deploy their services. Do not infer a successful rollout from GitOps sync alone.

Before enabling traffic:

1. Merge and apply the `legal-process` Pod Identity association in `sandbox-platform/db-backups.tf`
   before enabling backups. In the follow-up GitOps change, remove the temporary backup exemption,
   configure `barmanObjectStore` and a scheduled base backup, then restart/admit the database pods
   with that identity. Create the first base backup and list S3 objects;
   `ContinuousArchiving=True` alone is not backup evidence.
2. Seed `legal-process/isds` and `account-service/protected-account` in OpenBao. The disabled
   baseline deliberately deploys neither ExternalSecret nor their environment references, so an
   unseeded integration cannot degrade Argo or prevent legal-process from starting. The enablement
   change must restore both ExternalSecret manifests, wire the product UUID into account and the
   ISDS credentials into legal-process. Keep ISDS polling and replies disabled until legal
   operations accepts the mailbox and trust anchors. The product UUID must name the fee-free
   protected-account catalog product.
3. Apply the account audience mapper to the live realm with `kcadm`; editing the cold-start import
   template does not update a running realm. Verify a real account client token has
   `aud=openbank-legal-process-service` and other clients do not acquire that audience.
4. Publish the legal-process image, sync namespace/CNPG/ExternalSecrets/NetworkPolicy/OPA and the
   service. Check `/q/health/ready`, generated bundle checksum, backup objects and mTLS. Run the
   real OIDC/JWKS/OPA smoke: named account allowed, wrong audience/principal denied, machine denied
   attestation, human intake allowed.
5. Deploy account with `LEGAL_PROCESS_SERVICE_URL`, named M2M secret, TLS material and product UUID.
   Then deploy admin-ui. Attest a synthetic receipt as a person and verify it from account M2M.

## Rolling out account V50 (token subjects)

From V50 only the approver recognised by the token `sub` can resume an interrupted opening. A replica
on the earlier version stores no `sub`, so an opening it approves and does not finish cannot be resumed
afterwards; an approver rejects it and the steps are taken again. An account already opened is kept.

1. Set `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true` in a rollout of its own with the current image.
   Read it back from the running pod: without it, an earlier image that starts after V50 does not
   recognise the newer migration.
2. Roll out the image with V50 and wait until no earlier replica is running.
3. Hand the requests that
   `SELECT id FROM protected_account_requests WHERE status = 'OPENING' AND approved_by_sub IS NULL`
   returns to a legal approver, who rejects each one with a reason. Their statutory deadline keeps running.

Before returning to an image without V50, let every `READY` or `PENDING_APPROVAL` request that already
has an account finish: only the V50 image refuses to withdraw it. `opened_account_id` can be empty, so
look for the opening key:

```sql
SELECT r.id FROM protected_account_requests r
JOIN account_idempotency i ON i.idempotency_key = 'protected-account:' || r.id
WHERE r.status IN ('READY', 'PENDING_APPROVAL');
```

## Rollback by state

Stop new approvals first by removing account's protected-product configuration. Do not disable
verified-notice enforcement. Keep legal evidence, accounts, migrations and outbox history.

- `PENDING_APPROVAL`: no account exists, unless the query above lists the request; then finish it. Otherwise withdraw through the normal two-person path or leave the
  request held while the old account/legal-process versions are restored.
- `OPENING` without `openedAccountId`: the approver repeats resume only after legal-process and the evidence are
  healthy. The fingerprinted idempotent opening prevents deliberate duplicate creation.
- `OPENING` with `openedAccountId`: resume uses only the stored account after an exact evidence
  version match. Do not open another account or delete the recorded account automatically.
- `ESTABLISHED`: rollback does not undo the legal fact. Legal and operations must escalate, review
  restrictions and follow any required court §304e process. Never rewrite/delete the account or
  evidence automatically.
- Emitted/consumed outbox events remain immutable history. Consumers must be idempotently paused or
  forward-fixed; no replay is allowed to create a second account or transfer funds.

No funds-routing consumer is activated. Its activation requires a versioned signed-evidence binding
for `payerAccount`, `enforcedAccount` and `receivedOn` and a separate money-path review.

## Requests stranded on a merged party

party-service refuses to merge a party with a request in progress. A request can still end up on a
merged party when the merge happened before that check was deployed, or when the request was filed
during or after the merge. To look for such requests, define a read-only libpq service for each of the
two databases and run:

```bash
python3 openbank-infra/scripts/protected-account-stranded-requests.py --account-service <name> --party-service <name>
```

It changes nothing and prints request ids without names. Exit code 0 means nothing was found, 1 means
something was listed, 2 means the check could not tell. `UNKNOWN-PARTY` marks a request whose party does
not exist in party-service.

Do not approve a listed request: the account would be opened for the retired party. Hand it to legal
operations, who decide how to continue for the surviving party. The statutory deadline still runs from
the original request date.

The account V40 evidence-version column is additive. Rollback is forward-only: deploy code that no
longer reads it, retain it for audit, and add a later reviewed migration only if schema removal is
explicitly approved. Never edit an applied migration.
