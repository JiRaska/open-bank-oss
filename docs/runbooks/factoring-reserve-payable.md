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
