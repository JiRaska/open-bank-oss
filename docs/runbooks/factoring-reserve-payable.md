<!-- SPDX-License-Identifier: Apache-2.0 -->
# Proposed retained purchase price payable for CZK factoring

**Decision requested from Accounting.** Review candidate GL **2210** for the liability to
a seller while the bank retains part of a purchased invoice. This is a separate posting
liability in the bank book. The bank retains an amount until release or another contractual
event. The seller's demand deposit increases only when an amount is actually made available.

| Property | Proposal |
| --- | --- |
| Code and name | 2210 · Factoring - Retained Purchase Price Payable |
| Book and currency | Bank, CZK only |
| Classification | Liability, normal credit balance, posting leaf, initially disabled |
| Customer dimension | None on the payable. Use a verified customer account on every deposit-control leg. |
| Control | Reconcile the payable to the outstanding held amounts per agreement and currency, independently from customer deposits. |
| Approval | Accounting owner confirms code, recognition, analytic and reporting classification. Verify product eligibility, approved terms and liability extinguishment with Credit Risk. |

[Proposed seed](factoring-reserve-payable.proposal.sql) follows the chart's stable test ID convention.
The proposal lives outside the Flyway path. It fails on an occupied code or identifier. Confirm both
against the target chart at review time and again before introduction. The proposed code and name are
internal. Accounting decides local statutory and financial reporting treatment. Do not copy the bank
seed into a different legal entity's chart.

## Worked example

The seller assigns an invoice for CZK 10,000. The advance is 8,000 and the fee is 100.
The gross holdback is 2,000. The liability after deducting the fee is 1,900. Amounts in
this example use the current synthetic contract's fee schedule and collection assumptions.

| Stage | Debit | Credit | Customer movement |
| --- | --- | --- | --- |
| Funding | Receivable 10,000 | Deposit control with seller 8,000 + fee income 100 + payable 2210 for 1,900 | Seller +8,000 |
| Collection | Deposit control with debtor 10,000 | Receivable 10,000 | Debtor −10,000 |
| Reserve release | Payable 2210 for 1,900 | Deposit control with seller 1,900 | Seller +1,900 |

After these three journals both the receivable and retained payable are zero. The seller
has received 9,900. The bank has booked the fee once. A partial credit note for 500 before
collection instead debits the payable and credits the receivable by 500. Full collection
of the reduced invoice then releases 1,400. Under recourse the remaining payable absorbs the
loss first. Only the remaining amount owed by or due to the seller changes its deposit.

## Read-only ledger preflight

Run the [reserve inspection](../../openbank-factoring-service/src/test/scripts/inspect_reserve_binding.sql)
with the ledger reader on the target chart, before staging and again before enabling a worker.
Use a read-only transaction and the ledger's search path. The report returns one aggregate row.
It contains no customer records. A missing table, a failed query or an unexpected result is a hold.

| Result | Required action |
| --- | --- |
| existing_accounts_match is false | Reconcile the reviewed CZK accounts for receivable, fee income and customer deposits before binding anything. |
| ABSENT | Both candidate identifiers are free in this snapshot. Wait for the chart decision. |
| IDENTITY_CONFLICT or INVALID_CLASS | Stop. Do not repair a reused identifier or reclassify another balance. |
| STAGED_DISABLED | Keep the worker off. Check the actual chart, reporting and activation approval separately. |
| ENABLED_REVIEW_REQUIRED | Match the reviewed account and its activation evidence independently. |
| existing_class_bindings is nonzero | Reconcile every association with the ledger owner. A count cannot approve a mapping. |
| intent_table_present is false | Install and verify the compatible ledger writer and its V57 migration before the new client. |

[Candidate client binding](factoring-reserve-payable.proposal.yaml) is a strategic merge
input outside GitOps. Render only against a copy of the inactive staging Deployment.
The assembled client must use the same UUID as the ledger-owned proposal. Inspect the
final manifest and its effective configuration together. Verify that only the candidate
binding and the dispatch flag differ from the input. Reject another account UUID even
if it has the same balance. Do not patch the running worker to prepare this review.

The existence of a table cannot prove the dedicated API is reachable. Under enforced bank
authorization, verify the reviewed dedicated posting path and intent reconciliation on the same
synthetic case. A customer deposit leg must carry a customer sub-account. The reserve must carry
none. Keep the candidate SQL outside the application migration directory during review.

## Approval and deployment gates

1. Confirm a posting CZK liability in the ledger-owned chart and the accounting-class mapping
   policy under ADR-0341. Confirm this payable is excluded from deposit balances, interest,
   deposit protection and per-customer booking events. Approve access and reconciliation ownership.
2. Stage the reviewed inactive row on a disposable database. Test exact identity, classification,
   non-control designation, uniqueness, mapping, reporting and both posting directions before
   a separate enablement decision. Recheck that payments and posting roles are segregated.
3. Independently validate the configured UUID in the posting client and verifier. Pin the reserve GL
   under `OPENBANK_FACTORING_LEDGER_RESERVE_PAYABLE` for the reviewed environment. Reconcile
   pending commands under their original terms. A lost response must never produce a second journal.
4. With grants enforced, exercise funding, credit note, recourse and reserve release before allowing
   normal intake. Verify the customer projection, trial balance, GL to subledger tie-out, dates,
   idempotent retry and the absence of a second transaction. Require two independent money-path reviews.

## Rollout order

The `deploy_holds` entry for `openbank-factoring-service` blocks a new image pin in GitOps until
the gates above are met. It does not block a manual `kubectl` apply, which needs the same gates.

1. Ledger may be deployed first or second. A new ledger answers an old factoring worker's
   unassigned deposit-control leg with 503, so that worker keeps retrying and nothing is reserved
   or posted. Funding, release, credit notes and recourse from the old worker wait until factoring
   is upgraded; collections are unaffected.
2. Before the factoring upgrade, provision and enable the approved GL and add the binding. The new
   service refuses to start a worker without it.
3. Replace every factoring replica. An old and a new worker share one task queue.

## Receivables funded before the change

Their reserve is on deposit control, not on the payable. Migration `V11` leaves
`factoring_receivables.reserve_on_payable` false for them, and for any funding whose journal id was
stored by the previous version. For such a receivable with a reserve above zero the new service:

- refuses a new credit note or recourse (409);
- stops a queued credit note, recourse or the automatic reserve release as `FAILED` with no ledger
  call, leaving it listed for an operator;
- still takes collections, and still records the customer side of a journal already posted.

A funding queued before the upgrade is submitted under the same key. If the previous version had
already reserved or posted it, the ledger rejects the changed lines and the operation stops for
reconciliation.

Releasing these reserves is an accounting decision. If Accounting approves a reclassification from
deposit control to the payable, post it as linked journals, set the flag for exactly the reconciled
receivables in a reviewed change, then retry the stopped operations. Nothing does this automatically.

Rollback: the column is additive and the previous image ignores it. The previous image debits
deposit control for every reserve, including reserves this version credited to the payable, and a
new ledger answers those legs with 503. Reconcile payable-funded receivables before rolling back.

## Existing entries

Use [the read-only synthetic scan](../../openbank-factoring-service/src/test/scripts/inspect_reserve_control.sql)
to list gross control legs that need investigation. Reconcile each source operation, current reserve,
past releases, reversal links, locked dates and subsequent corrections separately. Prepare any remedy
as linked, operator-reviewed corrections in an allowed accounting period through the standard posting
fence. Preserve the journal history. Prove that the correction does not change the customer's available
balance twice. Review any residual per accounting day with the close owner before signing off.

If this proposal is rejected, discard the proposed migration before promotion. After introduction,
preserve all used identifiers and journal history. Disable dispatch under change control and reconcile
open reservations before withdrawing the account from service.
