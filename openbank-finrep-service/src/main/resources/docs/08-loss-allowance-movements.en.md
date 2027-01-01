# Loss allowance movements (F 12.01, F 12.02)

F12.01 shows how the allowance for loan losses moved from 1 January to the report date, by IFRS 9 stage. F12.02 shows the principal of loans that ended the period in another stage. Both are cumulative within the calendar year, like F02.00.

## Why F 12.00 is not reported

The EBA has two sets of F 12 templates. F 12.00 is for institutions that report under national accounting standards. F 12.01 and F 12.02 are for institutions that apply IFRS 9. The platform's loan provisioning follows IFRS 9, so F 12.00 does not apply and the service rejects it as an unknown template.

## Source and columns

The figures come from `GET /api/v1/lending/reporting/allowance-movements`. The read uses the switch `OPENBANK_FINREP_LENDING_ENABLED`. Only the "Loans and advances" rows are stated: r0080 (stage 1), r0250 (stage 2) and r0430 (stage 3) in F12.01, and r0070 in F12.02.

The template reports an allowance as a negative amount. Every F12.01 cell is therefore the lending amount with the opposite sign.

| Column | Content |
|---|---|
| c0010, c0100 | Opening and closing balance |
| c0020 | First allowance of loans granted in the period |
| c0030 | Release on repayment, settlement, unwinding or voiding |
| c0040 | Change of credit risk, including moves between stages |
| c0080 | Release on write-off |
| c0090 | First allowance of older loans that had none recorded at the start of the period |

F12.02 amounts are positive. Each loan is counted once, by its first and last stage of the period. Loans without an assessment for the report date are not in the figures. Without a provisioning cycle for that date no amount is stated, because an empty answer is then unknown, not zero.

## Comparison with the ledger

F12.01 compares two amounts per currency with the allowance accounts GL 1400 (CZK), 1401 (EUR), 1402 (USD) and 1403 (GBP):

- **Closing balance** with the account balance at the end of the month: `ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER`. The ledger states balances at month end only. On any other report date this comparison is left out and `ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH` says so.
- **Net movement** with the account's movements from 1 January to the report date: `ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER`.

A difference is a data gap with both amounts. The cells keep the lending figures. Frozen evidence needs an attested close of every month from January, so an open month returns 409.

A difference is not always an error. Lending and the ledger can date the same event differently:

- Postings of a ledger backfill carry the cut-over date in the ledger.
- A release made just after midnight before lending API 1.55.0 was posted one day before the assessment it releases.
- A voided backfill finished under a second request counts in lending from the date of the first request.

A posting that has not been delivered yet also shows as a difference. An error that moves an allowance between stages of one currency does not show, because the ledger keeps no stage.

## Data gaps

Both templates always carry data gaps, so the preflight blocks their packaging.

- **Always in F12.01:** modification effects (c0050), changes of the estimation method (c0070), recoveries and direct write-offs (c0110, c0120, c0125), sectors, collective or individual assessment, and the stages the ledger cannot confirm. The first two are part of c0040, and the gap gives the number of loans affected.
- **Always in F12.02:** accrued interest, sectors, and the missing comparison with the ledger, which keeps no stage.
- **Always in both:** loans credit-impaired at origination, and debt securities and commitments. F_12.01.b and the totals are not stated.
- **When the data shows it:** an incomplete provisioning cycle, loans without an assessment, ended loans without a release, a demonstration risk model, foreign-currency loans, and amounts in c0090.

A missing or contradictory lending answer never becomes a zero. The request fails as described under "Failed reads" in the README.
