# analytics-sink alerts

Hand-written companion to the generated `svc-analytics-sink.md` (which is regenerated and must not
be edited). Alert rules: `openbank-infra/gitops/components/observability/prometheus-rules-analytics-sink.yaml`,
held by `openbank-infra/tests/promtool/analytics_sink_backlog_alerts_test.yaml`.

Readiness of the sink is deliberately not an ingest signal (#19268): a Ready pod does not mean the
sink is draining or that nothing was quarantined. These two alerts are that signal.

## AnalyticsSinkConsumerBacklog

Consumer group `analytics-sink` (or the fallback `openbank-analytics-sink`) has had unconsumed
records for 30 minutes without ever reaching zero lag, or the `analytics-sink` group reports no lag
series at all while the Kafka exporter is up.

1. Is the consumer assigned partitions? `kafka_consumergroup_lag` per partition, and the pod logs
   (`kubectl logs -n analytics deploy/analytics-sink`) for rebalance or authorization errors.
2. Topic access: a missing topic ACL stops consumption without crashing the pod.
3. If the pod was scaled to zero, make sure it woke and is draining.
4. Records stay on the source topic until retention deletes them, so a stalled consumer loses nothing
   by itself, but analytics goes stale. Fix the cause, then watch the lag fall to zero.

It does NOT fire for a ClickHouse outage. A failed write is retried, then NACKED to
`openbank.dlq.analytics-sink.analytics-events-in`, and the offset advances, so lag stays at zero and
the outage shows as `DeadLetterTopicGrowing`. Follow `docs/runbooks/dlq-undrained.md` for those
records (a DLQ value that starts with a quote was parked before the serializer fix: unwrap one JSON
string layer before replaying).

Not detected: a single partition or topic of the group disappearing while the others report lag, and
the fallback group disappearing. A large `openbank_analytics_ingest_lag_seconds` alone is not a fault:
it is the age of the last event, and a replayed event is old by definition.

## AnalyticsSinkQuarantinedRecords

`openbank_analytics_dead_letter_total` increased in the last 30 minutes. The sink parked a message in
`dead_letter_events` and acknowledged it: an unparseable payload, an unknown schema, or a
party-bearing event with no party. These never reach a Kafka DLQ and consumer lag does not show them.

1. Read `dead_letter_events.error` for the new rows.
2. Fix the producer (usually an unknown or newer schema, or a missing party id).
3. Replay `raw_payload` through the normal mapping path.
   For a message that could not be parsed it holds only the topic, partition, offset and size (`bytes=`): read
   the message from the source topic while that is retained.

The gauge is per process and resets on restart; the alert stays up about 30 minutes after a new
record on a running pod, and about 10 minutes when the record was already there at the pod's first
scrape (the count and `dead_letter_events` keep the history). Not counted yet: the two quarantine paths of the optional customer MCP channel consumer.
