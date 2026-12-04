# delegation-service alerts

Alert procedures for `openbank-delegation-alerts` rules that are not generated into
`svc-delegation.md`.

## DelegationPaymentOutcomeUnrecognised

`DomesticPaymentOutcomeConsumer` acked a record on `openbank.domestic.payment.events` it could not
classify: an unknown or missing `ce-type`, or a `status-changed` / `finalized-absent` body it could
not read. If the record was an outcome, its spend reservation stays RESERVED and keeps consuming
the grantee's ceiling.

1. Find the records: the consumer logs `[delegation-payment-outcome] unrecognised ce-type <type>`
   or `undecodable payment event`.
2. A new `ce-type` the rail started publishing: decide whether it settles a reservation and teach
   the consumer (and its pact) before it matters; otherwise add it to the ignored set.
3. An unreadable outcome: read the payment's status in domestic-payment and settle the reservation
   through `POST /api/v1/delegations/{id}/reservations/{rid}/confirm` or `/release`.

## DelegationPaymentOutcomeConflictRate

More than 5 % of settling outcomes found their reservation already in the opposite terminal state.

- Before the edge switch (customer-edge still confirms on the rail's 2xx), every REJECTED or
  CANCELLED delegated payment is a conflict: the reservation is CONFIRMED and only RETURNED may
  release a CONFIRMED one. That is the #16000 defect made visible, not a new fault; finish the
  switch-on order (consumer, rail binding, edge switch) rather than silencing the alert.
- After the edge switch, a sustained share means a second writer settles reservations against the
  outcome. Look for confirm/release REST calls on reservations bound to a payment.

## DelegationProposalExpiryRowsParked

`PaymentProposalExpirySweepJob` could not expire one or more PENDING payment proposals past their
expiry, and has parked them (per pod, one-hour retry). Each row was rolled back alone, so the
party's other proposals and every other party still expired normally. A parked proposal stays
PENDING in storage but is refused on read, so it cannot be approved. Its `PaymentProposalExpired`
event is never published.

1. Find the ids: the pod log line `payment-proposal.expiry.sweep parked proposal <id>: <exception class>`.
2. The exception class says which kind it is. A load failure (`IllegalArgumentException` from the
   aggregate) means the stored row does not satisfy the current proposal invariants, for example a
   payload hash that does not describe the payload. A check violation from the V38 guard trigger
   means the row is not in a state that may become EXPIRED.
3. Fix the row's cause through a reviewed forward migration or code change. Never edit the row by
   hand: the table is append-only evidence, and the guard trigger refuses most edits anyway.
4. The gauge clears within an hour of the fix, when the parked row is retried and expires.
