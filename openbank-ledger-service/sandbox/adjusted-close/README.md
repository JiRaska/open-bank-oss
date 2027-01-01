# Synthetic bank adjusted close

An explicitly enabled operator can take the oldest eligible CUTOFF day to terminal
**ADJUSTED**. The report is `sandbox_close.evidence` ordered by business date.
Keep the original BREAK and raw balances in incident and monthly reporting. Only
ordinary tied-out days qualify for the ordinary readiness attestation. The event
uses the existing AccountingDayTransitioned envelope. Upgrade readers to understand
ADJUSTED before enabling this branch.

## Installation and trust boundary

Use either a synthetic-only database ending in `_sandbox` or a separately
registered shared **test bank**. On a shared instance the cluster administrator
must independently confirm the test environment against the deployment inventory,
exclude production data and other tenants, and attest the physical target before
installation. This opt-in belongs outside the application and fleet migrations.
The installer needs EXECUTE on pg_catalog.pg_control_system(). The DBA provisions
a protected NOLOGIN role named `sandbox_close_registration` with no members and
a comment of the form `sandbox-bank:<system_identifier>:<database_oid>:openbank_ledger`.
Keep role administration and database ownership outside all service and review
identities. The signed change record must identify the target and incident dates.
A physical copy can retain both identifiers. Exclude the registration from any
restore and keep this feature disabled outside the reviewed environment.

Each proof rechecks registration. Shared test history, including ordinary entries,
contributes to the raw population, fingerprint and residual. Every source and
correction still needs its own synthetic flag. Never relabel a journal.
Remove the registration after use. Stop postings, reserve releases,
tie-out schedules and other writers for the reviewed batch. Require day-lock
enforcement. Stay on the standard path in all other deployments.

Have the sandbox DBA inspect and apply [install.sql](install.sql) in one transaction
after the normal Ledger migrations. It expands the sandbox status check and adds
a deferred evidence guard. The installer must own the day table and have read
access to the input relations, including the tie-out run lock. Run the installer as the
dedicated NOLOGIN day owner. It needs database CREATE, REFERENCES on the
participation ID, pg_control_system() for
shared registration, and sufficient rights for the SHARE lock on tie-out runs.
The installer rejects a login, superuser, role or database administrator,
replication, BYPASSRLS or close group membership. Keep the owner separate from
the application and deny application logins membership in the owner role.
Approval and evidence rows are append-only. The public schema must exclude
untrusted writers. Provision six
non-login group roles before installation.

* `sandbox_close_accounting` and `sandbox_close_risk` have separate, individually
  authenticated logins. Use direct sessions with distinct principals. Keep group
  membership disjoint and map one human to one login. A pooled or impersonated
  review identity is unsuitable.
* `sandbox_close_billing` is an independent billing controller. The controller
  has no Ledger posting, operating, accounting or risk-review entitlement.
* `sandbox_close_interest` and `sandbox_close_lending` belong to separate
  source custodians. Neither can post, operate, attest for another service or
  approve the decision. Retain direct personal login identities through commit.
* `sandbox_close_ledger` belongs exclusively to the service login. It can submit
  the transition for verification. Give operators the existing Ledger approval
  permission and keep the service login separate from the owner and reviewers.

## Evidence sequence

1. Reconcile source operations with Factoring, including customer ownership,
   independently verify the classification of the enabled CZK reserve liability
   and retain the payout hold. This procedure reads existing synthetic journals.
   Each reviewed forward posting must already have been made on an open day via
   the authorized writer with key `reserve-adjustment:<original-journal-uuid>`
   and the exact unassigned debit and payable credit. Record the source review
   in the restricted change record. Corrections must share a later booking day.
2. After cutoff and participant completion rerun the bank tie-out for each day
   and the correction day. Confirm the original single BREAK and forward OK.
   The verifier checks the complete journal population twice. Budget the scan
   for a small sandbox. Every daily participant needs its own timely source receipt.
   A completed pass can have no work. Unresolved refusal, waiver, late evidence,
   undeclared work or an unexplained skip blocks the transition. A billing skip
   requires the additional controls below. The monthly
   readiness rules still require coverage of the configured jobs and exclude
   adjusted days.
3. For each day in order, each reviewer queries `SELECT sandbox_close.proof(:day)`
   and retains the returned JSON. Check journal identities, amount, residual,
   participant receipts and the two run records. Submit the exact reviewed JSON
   to `sandbox_close.review(:day, :capacity, :reviewed_json)` as accounting or risk.
   A changed snapshot requires fresh reviews. Keep both reviewers separate from
   the authenticated operator. Use UTC for audit exports.
4. Only with the sandbox installer present, enable
   `openbank.ledger.sandbox-adjusted-close=true` and set
   `openbank.ledger.day-lock.mode=enforce`. Use the operator-only
   `POST /api/v1/ledger/accounting-days/{businessDate}/adjusted-close`.
   Supply `Idempotency-Key: adjusted-close:<ISO date>`. A repeated submission
   returns the committed result. Retry an optimistic conflict with the same key.
   Confirm `status=CUTOFF` and `adjusted=true` on v1.
   The versioned day update, evidence and outbox share one
   transaction. Check the resulting day, event, raw verdict and immutable approval
   receipts before proceeding. A failed gate leaves the day at CUTOFF.
5. Turn off the feature and revoke all six group memberships. Preserve evidence
   and the expanded status constraint. Keep a reader-compatible binary after use.
   For a full rehearsal rollback destroy only the disposable copy.

## Regression

Run `bash sandbox/adjusted-close/test.sh` from the service root with Docker.
The script creates a network-isolated database and checks a twelve-day sequence
with two funding cohorts, a later correction date and negative controls. The
Gradle verification lifecycle includes this script. Only the fixture emulates
database logins and the service update.

## Rehearsal with one available person

A single developer may run the regression above on the disposable, networkless
PostgreSQL container. Its logins and signatures are fixtures. The result can
support a change request only. Never copy those identities, source cases,
registration or decisions onto a shared database. The HTTP regression also
uses a dedicated disposable database and the same SQL controls. It preserves
the historical reports across rollback, parallel submissions and retry.

On the shared test bank, one operator can prepare the complete evidence batch.
Use read-only exports in signed, versioned storage. Resolve disagreements and
check the report identities again before review. Source controllers and the
two reviewers each use their own authenticated identity. A role switch, an
extra login for the same operator, a model recommendation or the passage of
time cannot establish independence. If a necessary person is unavailable,
keep the batch pending. The posting hold and the raw control verdict remain.

## Independent billing evidence

A disabled scheduler does not establish that nothing was due. Follow ADR-0342
for an explained skip. Require the exact service receipt for the correct month,
zero activity, no exercised job and independent evidence of an empty cycle.
Under the posting freeze the billing controller runs [billing-calendar.sql](billing-calendar.sql)
on the authoritative Billing database for the monthly cycle. Verify the source
database, retention coverage and effective schedule against the dated configuration.
An empty query result, partial history, unpaid obligation, any assessed or scheduled
work, or an unexplained outage blocks confirmation. Retain the output, calendar
and authorization in a signed evidence file. The controller submits
`sandbox_close.confirm_idle_billing(:day, :source_run_id, :sha256_of_signed_file)`
in a personal session for the exact latest source receipt. The database binds
the file digest and signer to the decision. It does not authenticate the external
file. Accounting and Risk must each validate the file and digest before review.
Keep the freeze through commit, or stop and reconcile the changed population.
The receipt stays SKIPPED and earns no monthly coverage.

## Dated reconciliation of refused work

This opt-in path only admits verified zero differences in the synthetic bank.
Preserve REFUSED in Ledger and MISSED in the source. Never replay a historical
posting, claim exercised jobs or supply monthly coverage. Keep the freeze in
force. Existing installations require a reviewed upgrade before use. Retain
the earlier schema and its decisions.

1. Obtain the latest report for the date from the authorized evidence export.
   Bind the signed case to the bank, date, service, report UUID, source run
   digest, reason and independent history digest. Attach the per-item comparison
   and all schedule and delivery obligations. Retain signed files privately.
2. Interest accepts only an isolated balance-read outage on accrual. Verify
   the complete eligible roster, original errors, original rate assignments,
   contemporaneous balances and every accrual. Check that no capitalization
   was due and no interest or posting is missing. Count processed items plus
   unavailable reads. Compare daily sums at six decimals after comparing
   each row. Reject offsetting item differences.
3. For Lending verify the missing due job and MISSED cycle independently.
   Require retained as-of exposure, collateral including releases, repayment,
   model and risk evidence, and original allowance, journal and delivery
   history. Check servicing and provisioning for the entire cohort.
   Compare expected and verified closing allowances at two decimals. A current
   register and matching adjacent days alone are insufficient. Any uncertain
   input, changed amount, missing posting or pending delivery stops review.
4. Only the corresponding source custodian may submit the dated case in a
   direct session. Use the same frozen inputs through the decision.

```sql
SELECT sandbox_close.reconcile(
    :day, :participant, :report_uuid, :source_run_id, :signed_case_sha256,
    :independent_history_sha256, :expected_count, :verified_count, :affected_count,
    :expected_czk, :verified_czk, :pending_count
);
```

The function checks the receipt, cause, counts, totals, zero pending work and
login. A digest identifies an external document. Accounting and Risk must each
authenticate the source signatures, recompute both digests and validate the
item-level comparisons against their independent records before step 3 of
the evidence sequence. Recheck all obligations under the freeze. Stop on any
uncertainty. A superseding report, lost source authority or conflicting role
invalidates the evidence. Incorrect attestations require separate review.
