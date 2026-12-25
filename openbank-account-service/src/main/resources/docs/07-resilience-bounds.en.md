# Resilience bounds — openbank-account-service

Operational reference for the declarative resilience configuration seeded in
`application.yaml` by the 2026-10 fleet sweep (billing #1682 convention). The
values below are held by the enforced CI gates `rest-client-timeouts` and
`datasource-pool-self-heal`; loosening them requires an explicit owner decision
in this file's service, not a silent edit.

## REST client timeouts

An unbounded wait on an upstream call is a defect in itself: one slow upstream
holds caller threads until the pool exhausts and the failure surfaces several
services away from its cause.

| Client | connect-timeout | read-timeout |
|---|---|---|
| `balance-service` | 2000 | 5000 |
| `party-service` | 3000 | 5000 |
| `sca-service` | 2000 | 2000 |
| `transaction-service` | 2000 | 5000 |

## Reactive datasource pool self-heal

Quarkus leaves `idle-timeout` / `max-lifetime` / `max-size` off by default, so a
transient DB blip that poisons pooled connections wedges the service until a pod
restart — with every health probe green (billing #1682: ~8h unreachable against a
healthy DB). These bounds make the pool discard suspect connections on its own.

- `idle-timeout` evicts a dead idle connection within the cleaner period.
- `max-lifetime` is the hard ceiling on how long any wedge can survive.
- `max-size` bounds a reconnect storm.

Configured values:

- `idle-timeout: 5M`
- `max-lifetime: 30M`
- `max-size: 20`

## Restriction snapshot barrier and fail-closed standing

`restriction-snapshots-in` consumes the compacted `openbank.restriction.snapshots` read model
from the external legal-operations boundary. The nested `auto.offset.reset: earliest` setting in
`application.yaml` ships with the connector so a new consumer group can rebuild the complete
projection. Do not move this channel into `account-service-msg-override`: GitOps would declare it
to the previously deployed image, which has no connector and would fail boot with SRMSG00071.

Before applying a record that cannot be processed, the consumer durably writes its exact
`(topic, partition, offset)` source barrier. Barrier-write outages are retried without a retry-count
limit, using exponential backoff capped at 10 seconds; cancellation is preserved. Such a record is
never ACKed, NACKed or sent to the DLQ before that barrier exists. Missing broker metadata remains
unsettled. After the barrier is durable, a conflicting record is NACKed so the connector's configured
DLQ applies.

Standing reads fail closed when projection storage or exact partition coverage cannot be proven:
callers receive UNKNOWN (`standing=null`, no active restriction IDs and `fresh=false`), never an
unrestricted answer. A transient read or Kafka Admin coverage failure recovers only after a later
read proves storage available and every current partition covered. A barrier-write outage instead
leaves its source record unsettled while the consumer retries indefinitely; restoring the failure
store lets that write finish, but does not remove an already durable barrier. Do not ACK, manually
commit offsets, NACK or replay a record merely to clear either outage.

### Kafka Admin connection used for the coverage proof

Each coverage check opens a short-lived Kafka Admin client. It takes its connection settings from the
connector block `mp.messaging.connector.smallrye-kafka` in `application.yaml`, so it uses the same
`KAFKA_SECURITY_PROTOCOL`, keystore and truststore variables as the consumer. The YAML source
registers dotted keys such as `security.protocol` with quotes; the adapter removes the quotes, and an
override of the unquoted key (properties file or environment variable) takes precedence. The bootstrap address comes from
`kafka.bootstrap.servers`. Request and API timeouts default to 10 seconds.

If the client cannot connect, coverage is unknown for the whole service, not for one account. The
account API then reports `mayDebit=false`, `mayCredit=false` and
`restrictionReason=ACCOUNT_RESTRICTION_UNKNOWN` for every account without a known active restriction,
and balance-service and transaction-service refuse new credits to those accounts. Debits are refused
only where a caller checks `mayDebit`: domestic-payment does so when its admission chain is enabled
(`OPENBANK_DOMESTIC_ADMISSION_ENABLED`, off by default). Do not treat a coverage outage as a debit
block.

| Signal | Meaning |
|---|---|
| WARN `Restriction coverage could not be read from Kafka (<exception class>)` | The check failed; coverage is unknown until a later check succeeds |
| `OutOfMemoryError: Java heap space` in `kafka-admin-client-thread` while the heap has room | The client speaks PLAINTEXT to a TLS listener and reads TLS bytes as a message length. Check the resolved `security.protocol`; do not raise the heap |

### Permanent source-failure reconciliation

A malformed, conflicting or retry-exhausted source record leaves a permanent row in
`account_restriction_source_failure`. While any row exists, global proof of absence remains
unavailable and standing remains UNKNOWN even after all later records are consumed. This is a
deliberate fail-closed availability incident, not a transient retry. There is no automatic expiry,
resolution flag or self-service unbarrier endpoint.

Recovery is a **manual, audited money-path procedure requiring two independently authorized
people**: the legal-operations snapshot owner must approve the source correction and replay, and a
different account-service operator must approve the barrier closure. Record both identities, the
incident/change reference, evidence and each approval in the immutable operational audit trail.
Tipping-off-classified payloads and legal restriction details must stay in the authorized forensic
channel, never in tickets, ordinary logs or chat.

1. **Freeze the failure identity, not the whole Kafka topic.** Read the exact
   `(topic, source_partition, source_offset)` row and preserve it with the incident evidence. For a
   conflict or retry-exhausted record, use authorized DLQ tooling to inspect
   `openbank.dlq.account.restriction-snapshots-in` and correlate the dead letter to that source
   identity using its original-record metadata. A malformed record is ACKed and dropped after its
   barrier is durable, so it need not have a DLQ entry; recover that payload from the source topic
   or legal-operations evidence instead. Inspect payloads only in the controlled forensic
   environment. Keep the barrier in place throughout investigation. If tampering or unauthorized
   publication is suspected, stop this procedure and open a security incident.
2. **Diagnose against the authoritative source.** The legal-operations owner compares the dead
   letter or recovered source payload with the source-of-truth restriction and stored projection.
   Check strict schema
   version 1, undeclared fields, required values, `restrictionId`, `revision`, `contentSha256` and
   `watermark`; for a conflict, compare the incoming and stored revision/content rather than
   assuming the newer arrival is authoritative. Do not edit projection or watermark rows to make
   the symptom disappear.
3. **Repair the source and replay in a controlled window.** Legal operations corrects the
   authoritative snapshot and emits a complete, schema-valid, correctly revisioned replacement, or
   approves an exact DLQ-to-source replay when the original record is proven valid. Replay through
   the normal consumer/projection path with the barrier still present; never bypass strict parsing,
   revision/conflict checks or barrier writes, and never hand-commit the live consumer group. Keep
   the replay scope to the affected restriction/source records and retain before/after evidence.
4. **Prove reconciliation across every partition.** Verify the expected projection revision,
   content hash and watermark, no new source-failure rows, and no unhandled matching dead letter.
   Using read-only Kafka Admin access, enumerate the topic again and confirm a non-empty, stable
   partition set and committed offsets at or beyond end offsets for every partition, including
   empty partitions. Repeat the partition enumeration to rule out a concurrent topology change.
   UNKNOWN is expected to persist until the final barrier-closure step.
5. **Close only the reconciled barrier.** After both authorized people approve the complete
   evidence, an authorized database operator runs this **manual SQL procedural step** in a
   transaction, substituting literal values from the preserved failure row:

   ```sql
   DELETE FROM account_restriction_source_failure
   WHERE topic = :topic
     AND source_partition = :source_partition
     AND source_offset = :source_offset
   RETURNING topic, source_partition, source_offset, failed_at;
   ```

   Require exactly one returned row and commit; abort if zero or multiple rows would be affected.
   Never use `TRUNCATE`, an unrestricted `DELETE`, or delete another failure to make coverage green.
   Multiple failures require independent reconciliation and approval for each exact source offset.
   Record the SQL result, operator, both approvers and timestamps in the audit trail.
6. **Re-prove before declaring recovery.** Recheck every partition and confirm the failure table is
   empty. Only then may a fresh coverage proof permit UNRESTRICTED for unaffected accounts; verify
   that genuinely restricted accounts remain restricted and monitor for recurrence. If any check
   fails, retain or restore fail-closed UNKNOWN and reopen the incident rather than clearing more
   barriers.

V41 and V42 are additive migrations. Rollback requires stopping snapshot consumers and projection
readers before reverting the image; otherwise old readers can misinterpret the new standing state
and old consumers cannot safely settle the new channel. Rollback does not reconcile or delete a
source-failure barrier: preserve projection, watermark, failure and DLQ evidence, and complete the
procedure above before re-enabling unrestricted proof of absence. Schema drops are a separate,
authorized operational action documented in the migration headers, not part of an emergency image
rollback.


