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

## DelegationReceiptSigningBacklog

**Meaning.** The oldest unsigned approval receipt (ADR-0401) is older than 15 minutes. Approvals
are unaffected; customers see their receipt as `PENDING`.

**Check.**

1. `openbank_delegation_receipt_stuck` by `reason`.
2. The delegation-service log for `signer_unavailable`.
3. Whether `openbank.delegation.receipt.signing-enabled` is true.

**Resolve.** Restore the signer. The signer retries every row with its own backoff, and no receipt is
dropped.

## DelegationReceiptStuck

**Meaning.** At least one receipt has failed to sign five or more times. The `reason` label says
why.

- `signer_unconfigured`: no managed receipt key is configured. Set `DELEGATION_RECEIPT_SIGNER=kms`
  together with the key id and `kid`.
- `signer_unavailable`: the managed key refused the request or could not be reached. Check the
  workload identity and the key policy.
- `canonicalisation_error` or `other`: a code defect. Escalate it. Do not edit the row.

## DelegationAuditChainLinkDead

**Meaning.** At least one of delegation-service's hash-linked audit envelopes (ADR-0401 D5)
exhausted the lifecycle outbox's bounded retries and is `DEAD` in `delegation_outbox`. The record
exists in the producer's database, but audit-service is missing that `seq`: there is a hole in the
evidence.

**Check.**

1. Find the cause in `last_error` of the dead links. Kafka, the topic
   `openbank.delegation.audit-chain` and the producer ACL are the usual suspects.
2. Confirm the topic and the Write ACL exist before redriving.

**Redrive.** Reset only this producer's chain rows. They all share one aggregate id:
`DelegationAuditChainWriter.AGGREGATE_ID`, the name-based UUID of `openbank-audit-chain:delegation-service`.

```sql
UPDATE delegation_outbox
SET status = 'PENDING', attempt_count = 0, last_error = NULL, claimed_at = NULL, updated_at = now()
WHERE aggregate_id = '<chain aggregate id>' AND status = 'DEAD';
```

The payload is never edited, so each envelope's hash still verifies. audit-service deduplicates
on the event id, so a link that did arrive earlier is not stored twice. The alert clears once the
gauge reads 0.

**Verify.** Run the offline chain verification over audit-service's stored envelopes for producer
`delegation-service`. It must report no gap.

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

## Rotating the approval-receipt key (ADR-0401 D2)

Rotate every 12 months, and immediately on any suspected compromise. Receipts are evidence for 10
years (ADR-0118), so a retired public key is never removed.

1. Create the new managed P-256 signing key in infrastructure-as-code. Note its key id, then pick
   a new `kid` and a window of 12 months, starting now.
2. Add the current key to `DELEGATION_RECEIPT_RETIRED_KEYS` as a JWK. Take it from
   `GET /api/v1/payment-proposal-receipts/keys` and set its `notAfter` to the rotation instant.
3. Set `DELEGATION_RECEIPT_KMS_KEY_ID`, `DELEGATION_RECEIPT_KID`,
   `DELEGATION_RECEIPT_KEY_NOT_BEFORE` and `DELEGATION_RECEIPT_KEY_NOT_AFTER` to the new key, and
   roll out.
4. Check the result: the key set lists the new key and the retired one, and a receipt signed
   after the rollout passes the offline verifier against that key set
   (`python3 .github/scripts/verify-approval-receipt.py receipt.json --keys keys.json`).

If the window is missing or has passed, nothing is signed. Receipts then stay `PENDING` and
`DelegationReceiptStuck{reason="signer_unconfigured"}` fires.
