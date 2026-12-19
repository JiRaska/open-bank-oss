# Dead-letter topic undrained

Fleet runbook for `DeadLetterTopicUndrained` and `KafkaExporterSeriesAbsent`
(`openbank-infra/gitops/components/observability/prometheus-rules-dlq-catch-all.yaml`, #18145).
Some topics have their own runbook, for example
[0028](0028-tax-reporting-withholding-dead-letter.md) for tax reporting. When the alert
names one of those topics, follow that runbook. Its domain steps take precedence over this one.

## What the alert means

The DLQ retains records. No record has arrived in the last 6 hours, so `DeadLetterTopicGrowing`
has already cleared, and no consumer group has drained the topic to its head for a whole day.
Kafka keeps a record after it is read, so the retained count cannot say whether a record was
handled. The lag of a committed consumer group can. If nobody acts, retention (30 days) deletes
the records and the events they carried are lost without a trace.

## Steps

0. **Get a temporary identity.** No standing principal may read a dead-letter topic. Add a
   `KafkaUser` named `dlq-replay` in `openbank-infra/gitops/components/kafka/`, with Read and
   Describe on the exact DLQ, Read, Describe and Delete on the `dlq-replay-` group prefix and, only
   for an approved replay, Write and Describe on the exact original topic. Before adding a Write grant, list every consumer group of that topic.
   Remove the file when the DLQ is closed. Argo CD does not prune it, so also run
   `kubectl -n messaging delete kafkauser dlq-replay` and check that its Secret is gone.
1. **Read the records.** Do not commit offsets while you read: use a throwaway consumer with no
   group, or a group you delete afterwards. Note the
   original topic, key and the failure headers the connector added (`dead-letter-reason`,
   `dead-letter-cause`).
   Then **look at the first character of the stored value.** If it is a quote (`"`) and the
   body is full of `\"`, the value was JSON-encoded a second time by the DLQ producer: the
   channel lacked an explicit `dead-letter-queue.value.serializer`. Such a record is a JSON
   string that contains the event, not the event. Unwrap exactly one JSON string layer
   (for example `jq -c fromjson` on the value, or `json.loads` once) and confirm the result
   starts with `{`. Do this before any replay, and read the `eventId` or any other field only
   after unwrapping: before it, the field is not there to read, and a dedupe or lookup keyed on
   it will find nothing. Never unwrap a value that already starts with `{`. A byte-for-byte
   replay of a still-wrapped record publishes a string, not an event, to every consumer of the
   original topic.
2. **Find the cause in the owning service.** The service is the second segment of
   `openbank.dlq.<service>.<channel>`. Check its logs around the record timestamps. Do not
   replay until the defect that dead-lettered the records is fixed and deployed. Otherwise the
   replay dead-letters them again.
3. **Choose one outcome per record:**
   - *Replay.* Before re-publishing, confirm that the consumer of the original topic is
     idempotent for this event type. Read its code: do not assume it. A consumer that is not
     idempotent can double-apply a replayed record that had partly succeeded. Re-publish with
     the original record **key and headers** preserved, since partitioning and dedup depend on
     them. For a **money-path** topic (`rules.yaml: money_path_services`), the owning team must
     sign off on the incident or issue before anything is re-published. Then consume the DLQ to
     its head under the committed group `dlq-replay-<service>`. Only a `dlq-replay-*` group
     clears the alert. Lag 0 in any other group does not count.
   - *Reconcile and discard.* Use this when the record is malformed or superseded. Record the
     decision on the incident or issue first. Then advance the replay group for **this DLQ
     only**. One group may read several DLQs, so always name the topic:
     `kafka-consumer-groups --group dlq-replay-<service> --topic <dlq-topic> --reset-offsets --to-latest --execute`.
     Never delete records from the topic. Once a record is discarded, retention deletes it
     30 days after it was written, and nothing can recover it after that. Copy whatever
     the reconciliation needs into the issue before that point.
4. **Verify.** `kafka_consumergroup_lag{topic="<dlq>",consumergroup="dlq-replay-<service>"}` is 0
   and the alert resolves on the next evaluation.

## KafkaExporterSeriesAbsent

Prometheus has no Kafka exporter series. Every DLQ and consumer-lag alert evaluates to nothing,
so it cannot fire. Check that the Strimzi Kafka Exporter pod is running and that its scrape
target is up, then fix it before you trust any Kafka alert. While the exporter is down, a DLQ
can fill without alerting.

## Known limits

- A replay without a committed `dlq-replay-*` group does not clear the alert. Step 3 asks for one
  for that reason.
- When no lag series exist for a DLQ (no group has ever read it), the alert fires. If lag
  series are missing fleet-wide, `KafkaExporterSeriesAbsent` fires as well.
- The alert stays quiet while records keep arriving. That case belongs to
  `DeadLetterTopicGrowing`.
