# 01 — Overview

A sandbox proof of concept for buying receivables, on synthetic data in CZK. It posts journals to the ledger and moves no money.

## Flow

1. Staff create a seller facility. One employee proposes the buyer limit and a different employee approves it.
2. An invoice is submitted and verified. A different person approves it.
3. Funding pays the seller the advance, books the fee and holds the rest as a reserve.
4. Cash from the debtor is allocated to the invoice. When the invoice is fully paid, the reserve goes to the seller.
5. A credit note is paid from the reserve. Recourse gives the unpaid invoice back to the seller; it is switched off by default.

The service sends each journal to `POST /api/v1/journals/factoring`. The ledger checks the caller and the synthetic data marker before posting. The receivable changes only when its ledger journal exists. A refused journal blocks the receivable until an operator retries the operation.

## Operator reads

Staff with `factoring:view` can open the admin workbench at `/factoring`. The service answers read requests for the portfolio overview, facilities, debtor limits, receivables, receipts, aging and dilution. A receivable page lists its events and accounting operations. These reads do not post journals or move money.

## Propose and decide a buyer limit

Use the following routes under `/api/v1/factoring`. A proposal affects the buyer across all suppliers.
The approved limit stays in force until the new one is approved. Creating a supplier facility is a separate action.

1. An operator or administrator sends `POST /debtor-limits` with `debtorIco`, a positive CZK
   `creditLimit` and an `Idempotency-Key`. HTTP 202 acknowledges the proposal. Save its `id`.
2. Read `GET /debtor-limit-reviews` for the oldest 100 pending proposals at most. Use
   `GET /debtor-limit-reviews/{id}` for a specific result, including a decision or expiry.
   Check the IČO, previous limit and version, requested amount, current usage and expiry.
   A null baseline and version zero mean the buyer has no approved limit yet.
3. A credit risk officer or administrator signs in with MFA and sends
   `POST /debtor-limit-reviews/{id}/decision` with a separate key, `APPROVE` or `REJECT` in
   `decision` and a non-blank `reason` (1–500 characters, no control characters). Both callers need a verified
   subject and one `person_id`. The two subjects and the two people must differ.

A proposal expires after 24 hours. The service rechecks time, the approved version and current
exposure under the buyer lock before approval. A rejection leaves the limit unchanged.
After a timeout, retry with the same identity, body and key. On 409, read the review by ID.
A changed baseline or an expired proposal requires a fresh proposal and a new independent decision.
If exposure exceeds the target, reconcile the open receivables before proposing another amount.
For a 403, check the issued staff claims, MFA on decisions, and the factoring policy. Changing
the key cannot fix a missing permission.

## Verify the company on a staff inquiry

`GET /api/v1/factoring/companies/{partyId}` uses the party UUID. The console requires both
party-detail and factoring read permissions. The service checks KYB on each read. A buyer
matches the verified Czech registration number including leading zeroes. A seller needs a
current, independently attested facility link for the same case and revision. Never match
on a seller label. Missing relationships are null, so the operator cannot infer zero exposure.
On 503 check the [KYB evidence procedure](../../../../../openbank-kyb-service/src/main/resources/docs/09-factoring-identity.en.md)
and retry a fresh read. Do not copy an earlier balance into the response.

Apply V9 before V10 and drain old direct writers before accepting proposals. If claim mapping,
review policy or KYB access fails, stop the affected commands or hide the company view.
Keep revisions, review decisions and evidence links for reconciliation during rollback.

## Retain a bank decision for one assignment

V12 stores one bank review for one retained document, facility, ceremony and ordered signer list.
The proposing person, their other accounts and the named signers cannot decide the same review.
A later read rechecks representation and the exact evidence revision. A changed party link or a
withdrawal ends eligibility. The register records a decision for delegation only. Funding and
client submission need separate controls.

This change has no request handler and no deployed assignment rule. Before enabling a writer,
verify authenticated staff and case sources, live representation, directory freshness, database
privileges, retention and audit access. The database records each proposal, decision and withdrawal
in `factoring_events` in the same transaction. Staff person ids and signer party ids are not yet
linked, so an employee who is also a signer is not detected. Apply V10 before V12. To roll back, stop the writer and retain the review history and
withdrawals. Never infer a grant from a missing row.

## Customer reads

The customer edge supplies the verified business in `X-Customer-Party-Id` and the person
acting for it in `X-Factoring-Actor-Id`. The service checks the edge identity and resolves
that pair to a seller and facility through an independent read mandate. Access stays
closed until the bank provides this binding.

The bank provides it in `FACTORING_CUSTOMER_READ_GRANTS`, one entry per person and company in the
form `actor:business:facility:kybCase`, separated by commas. Store the value in a Secret, because it
identifies customers. The edge needs its own `actor:business` entry in `FACTORING_READ_GRANTS`. On every
read KYB must still attest the same company under the same case, so a closed, merged or re-onboarded
company loses access at once. One malformed entry refuses every read and logs an error. To withdraw a
grant, remove it from both Secrets and restart the pods.

`GET /api/v1/factoring/customer/receivables` matches both the invoice and its facility
to the seller before sorting or paging. `GET /api/v1/factoring/customer/receivables/{id}/estimate`
checks the same scope and uses the facility's current terms and remaining seller
capacity. Only submitted, verified or approved invoices awaiting funding qualify for
an illustration. The estimate leaves the shared debtor limit untouched. The seller
receives the reserve only after the debtor pays in full.

## Reserve posting prerequisites

The retained purchase price is a liability to the seller. Before enabling accounting, verify that
the reserve payable is a separate, approved CZK liability account. The worker checks for four
distinct nonzero ledger account identifiers when it builds a journal. That check cannot establish
the accounting classification. An operation can already be queued when the check fails. Stop
dispatch and reconcile pending and failed operations before retrying with the original keys.

Invoices funded before the reserve had its own account keep it on deposit control. For them a credit
note or recourse is refused, and an automatic reserve release stops for an operator, until an
approved accounting reclassification. Collections continue.

## Not included

Payments, bank statements, independent registry or sanctions screening, and reading invoices with AI. The AI endpoint always abstains.
