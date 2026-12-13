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

- `signer_unconfigured`: no managed receipt key is configured. Approvals are not affected; their
  receipts wait. Once the key is applied (`delegation-receipt-kms.tf`), set
  `DELEGATION_RECEIPT_SIGNER=kms` and `DELEGATION_RECEIPT_KMS_KEY_ID`. There is no `kid` setting:
  the `kid` is derived from the key's public key. The waiting receipts are then signed.
- `signer_unavailable`: the managed key refused the request or could not be reached. Check the
  workload identity and the key policy.
- `signature_mismatch`: the signature did not verify under the key's own public key, which points
  at a wrong key behind the alias or a signer fault. Nothing is stored. Check the alias target, and
  escalate.
- `signature_malformed`: with receipt v2 on, the ML-DSA-87 key answered with a signature that is not
  4627 bytes. Nothing is stored. Check that `DELEGATION_RECEIPT_ML_DSA_KMS_KEY_ID` names an
  `ML_DSA_87` key, or set `DELEGATION_RECEIPT_FORMAT=v1` to sign v1 again, and escalate.
- `other`: a code defect. Escalate it. Do not edit the row.


## DelegationReceiptGaugesAbsent

**What it means.** For 15 minutes delegation-service has been scraped and up, but Prometheus has
had no `openbank_delegation_receipt_oldest_pending_age_seconds` or no
`openbank_delegation_receipt_stuck`. Both are registered at boot, so `DelegationReceiptSigningBacklog`
and `DelegationReceiptStuck` cannot fire while either is missing: an unsigned receipt goes unnoticed.

**What to do.** The pod is scraped, so the receipt signing relay did not register its gauges or a
metric was renamed: read the boot log and `/q/metrics` on the management port. Until the gauges
are back, check `delegation_approval_receipts` for old `PENDING` rows by hand.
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

**Verify.** `openbank_delegation_audit_chain_dead_links` reads 0. Once the consumer has caught
up, `openbank_audit_chain_ingested_seq{producer="delegation-service"}` equals
`openbank_delegation_audit_chain_head_seq` and `DelegationAuditChainIngestLag` is clear. No
offline verifier entry point exists for the stored envelopes yet; those two gauges are the checks
to run.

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

## DelegationAuditChainIngestLag

**Meaning.** For 30 minutes, delegation-service's audit chain head
(`openbank_delegation_audit_chain_head_seq`) has been ahead of the highest link audit-service
stored (`openbank_audit_chain_ingested_seq{producer="delegation-service"}`). The consumer
`delegation-audit-chain-in` is stuck or slow. A link that never left the producer is a different
alert, `DelegationAuditChainLinkDead`.

**Check.** Look at the consumer lag of group `audit-service-delegation-audit-chain`, the retry
topics `openbank.retry.audit.delegation-audit-chain-in_retry_*`, and the DLQ
`openbank.dlq.audit.delegation-audit-chain-in`.

## DelegationAuditChainHealthAbsent

**What it means.** For 15 minutes delegation-service has been scraped and up, but Prometheus
has had no `openbank_delegation_audit_chain_dead_links` or no `openbank_delegation_audit_chain_head_seq`. Both are registered when delegation-service
boots, so a healthy pod always reports them. While they are missing, `DelegationAuditChainLinkDead`
and `DelegationAuditChainIngestLag` cannot fire: a DEAD link would go unnoticed.

**What to do.** The pod is scraped, so the health bean did not register or the metric was
renamed: read the boot log and `/q/metrics` on the management port. Until
the gauges are back, check `delegation_outbox` for DEAD rows of the audit-chain aggregate by hand.

## Arming the delegation audit-chain consumer (post-merge, one-time)

The channel `delegation-audit-chain-in` ships disabled. GitOps cannot name it before an
audit-service image declares it: `msg-channel-image-parity` would refuse the change, and
SmallRye would refuse to boot. Arm it in this order:

1. **First, and do not continue without it:** prepare the absence rule for the ingested side.
   Until the consumer is armed `openbank_audit_chain_ingested_seq` is absent by design, so
   `DelegationAuditChainIngestLag` is declared `not-applicable` for absence. Write
   `absent(openbank_audit_chain_ingested_seq{producer="delegation-service"})` (gated like
   `DelegationAuditChainHealthAbsent`) with a promtool case, and change the lag alert's
   `absence` annotation to point at it. It ships in the SAME change as step 4: merged earlier it
   fires while the consumer is still off, and step 4 without it leaves a consumer that stops
   after arming unable to raise the lag alert. Do not run step 4 without it.
2. Deploy an audit-service image built from a commit that contains `delegation-audit-chain-in`.
3. In `audit-service-msg-override.yaml`, add
   `mp.messaging.incoming.delegation-audit-chain-in.group.id=audit-service-delegation-audit-chain`
   and `mp.messaging.incoming.delegation-audit-chain-in.auto.offset.reset=earliest`. The group's
   Read ACL is already in place.
4. In `audit-service.yaml`, set `AUDIT_DELEGATION_AUDIT_KAFKA_ENABLED=true`.
5. Confirm the result. `openbank_audit_chain_ingested_seq{producer="delegation-service"}` appears
   and reaches `openbank_delegation_audit_chain_head_seq`. `DelegationAuditChainIngestLag` does
   not fire, or clears. `openbank_delegation_audit_chain_dead_links` reads 0.

**How late arming can be.** Until the consumer is armed, links wait on the topic, which keeps them
for 30 days. In the producer's outbox, SENT rows are purged after 7 days. A replay from the
producer is therefore possible for 7 days, and a replay from the topic with `earliest` for 30
days. Arm well inside 30 days of the first proposal decision. After that, links older than the
topic retention exist only in the producer database: a gap, and a manual export.
