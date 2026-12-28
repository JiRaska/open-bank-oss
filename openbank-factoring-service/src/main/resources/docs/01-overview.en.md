# 01 — Overview

A sandbox proof of concept for buying receivables, on synthetic data in CZK. It posts journals to the ledger and moves no money.

## Flow

1. Staff create a seller facility and a limit for each debtor.
2. An invoice is submitted and verified. A different person approves it.
3. Funding pays the seller the advance, books the fee and holds the rest as a reserve.
4. Cash from the debtor is allocated to the invoice. When the invoice is fully paid, the reserve goes to the seller.
5. A credit note is paid from the reserve. Recourse gives the unpaid invoice back to the seller; it is switched off by default.

The service sends each journal to `POST /api/v1/journals/factoring`. The ledger checks the caller and the synthetic data marker before posting. The receivable changes only when its ledger journal exists. A refused journal blocks the receivable until an operator retries the operation.

## Operator reads

Staff with `factoring:view` can open the admin workbench at `/factoring`. The service answers read requests for the portfolio overview, facilities, debtor limits, receivables, receipts, aging and dilution. A receivable page lists its events and accounting operations. These reads do not post journals or move money.

## Customer reads

The customer edge supplies the verified business in `X-Customer-Party-Id` and the person
acting for it in `X-Factoring-Actor-Id`. The service checks the edge identity and resolves
that pair to a seller and facility through an independent read mandate. Access stays
closed until the bank provides this binding and enables the policy for the edge.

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

## Not included

Payments, bank statements, sanctions and company checks, and reading invoices with AI. The AI endpoint always abstains.
