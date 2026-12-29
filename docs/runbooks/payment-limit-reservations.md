# Domestic payment limit reservations

Before enabling `OPENBANK_DOMESTIC_PAYMENT_LIMITS_ENABLED`, verify the account-service reservation API,
the rail-specific caller policy and approved per-payment and daily amounts for every supported account currency.
Test a refusal and a retry with the same payment ID. The limit day follows Europe/Prague.

## DomesticPaymentLimitUnavailable

The rail cannot reserve the amount and keeps the payment unsent. Check account-service availability and
the named service identity. Check the response code for `PAYMENT_LIMIT_NOT_CONFIGURED` and compare
`openbank.account.payment-limits.defaults` with the approved configuration for that currency.
An over-limit refusal is a valid decision. A technical rejection after retries is terminal.

## DomesticPaymentLimitSettlementFailed

Find the payment ID in the rail's confirmation or release warning. Compare the stored payment outcome,
the scheme record and the matching reservation in account-service. A lost response can leave the operation
already completed. Verify the reservation's account, rail and state before any retry.

A retry of the submission activity uses the recorded outcome to finish the reservation. It never submits
a terminal payment again. A cancellation or rejection can win while the initial reservation is in flight.
When the dispatch claim then fails, the activity reads the current payment and releases only if the
cancellation or rejection has no dispatch marker. A rejection during booking can follow scheme acceptance.
With a marker, inspect the scheme record before taking any action on such a rejection. The settlement
operation is idempotent on the originating rail. A retry of the activity is not a periodic recovery job.

- If accepted, confirm through the originating rail under the same payment ID.
- If definitively unsent or refused, release through that rail with the original ID.
- If the outcome is uncertain, keep the amount reserved and reconcile with the scheme.
  Never send a second payment to resolve a reservation.

After restoring service, check the counters for fresh failures and verify each affected reservation.
The alert clears when the observation window expires, even if an old reservation is still open.
