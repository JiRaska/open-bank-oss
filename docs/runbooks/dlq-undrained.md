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

1. **Read the records.** Do not commit offsets while you read: use a throwaway consumer with no
   group, or a group you delete afterwards. Note the
   original topic, key and the failure headers the connector added (`dead-letter-reason`,
   `dead-letter-cause`).
2. **Find the cause in the owning service.** The service is the second segment of
   `openbank.dlq.<service>.<channel>`. Check its logs around the record timestamps. Do not
   replay until the defect that dead-lettered the records is fixed and deployed. Otherwise the
   replay dead-letters them again.
3. **Choose one outcome per record:**
   - *Replay.* Re-publish the record to the original topic. The consumers are idempotent by
     event id. Then consume the DLQ to its head with the committed group `dlq-replay-<service>`.
     That group's lag of 0 is what clears the alert, and it records that the backlog was handled.
   - *Reconcile and discard.* When the record is malformed or superseded, record the decision
     on the incident or issue. Then advance the `dlq-replay-<service>` group to the head
     (`--reset-offsets --to-latest --execute`). Never delete records from the topic.
4. **Verify.** `kafka_consumergroup_lag{topic="<dlq>",consumergroup="dlq-replay-<service>"}` is 0
   and the alert resolves on the next evaluation.

## KafkaExporterSeriesAbsent

Prometheus has no Kafka exporter series. Every DLQ and consumer-lag alert evaluates to nothing,
so it cannot fire. Check that the Strimzi Kafka Exporter pod is running and that its scrape
target is up, then fix it before you trust any Kafka alert. While the exporter is down, a DLQ
can fill without alerting.

## Known limits

- A replay without a committed consumer group does not clear the alert. Step 3 asks for one
  for that reason.
- The alert stays quiet while records keep arriving. That case belongs to
  `DeadLetterTopicGrowing`.
