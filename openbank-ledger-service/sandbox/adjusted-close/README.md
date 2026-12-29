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
access to the input relations, including the tie-out run lock. Use a dedicated
non-login owner with trusted schema creation rights. Approval and evidence rows are append-only. The public schema must exclude untrusted writers. Provision three
non-login group roles before installation.

* `sandbox_close_accounting` and `sandbox_close_risk` have separate, individually
  authenticated logins. Use direct sessions with distinct principals. Keep group
  membership disjoint and map one human to one login. A pooled or impersonated
  review identity is unsuitable.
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
   A completed pass can have no work. Only a calendar-based billing skip with
   no activity qualifies. A disabled worker, refusal, waiver or undeclared job
   blocks the transition. Verify the billing schedule independently. The monthly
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
5. Turn off the feature and revoke the three role memberships. Preserve evidence
   and the expanded status constraint. Keep a reader-compatible binary after use.
   For a full rehearsal rollback destroy only the disposable copy.

## Regression

Run `bash sandbox/adjusted-close/test.sh` from the service root with Docker.
The script creates a network-isolated database and checks a twelve-day sequence
with two funding cohorts, a later correction date and negative controls. The
Gradle verification lifecycle includes this script. Only the fixture emulates
database logins and the service update.
