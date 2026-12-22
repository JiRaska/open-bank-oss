# 01 — Overview

A sandbox proof of concept for buying receivables, on synthetic data in CZK. It posts journals to the ledger and moves no money.

## Flow

1. Staff create a seller facility and a limit for each debtor.
2. An invoice is submitted and verified. A different person approves it.
3. Funding pays the seller the advance, books the fee and holds the rest as a reserve.
4. Cash from the debtor is allocated to the invoice. When the invoice is fully paid, the reserve goes to the seller.
5. A credit note is paid from the reserve. Recourse gives the unpaid invoice back to the seller; it is switched off by default.

The receivable changes only when its ledger journal exists. A refused journal blocks the receivable until an operator retries the operation.

## Not included

Payments, bank statements, sanctions and company checks, an admin screen, and reading invoices with AI. The AI endpoint always abstains.
