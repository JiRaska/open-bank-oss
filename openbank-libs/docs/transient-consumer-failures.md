# Transient consumer failures are retried, not dead-lettered

`com.openbank.libs.messaging.TransientInfrastructureFailure.isTransient(failure)` tells a Kafka
consumer whether a failed record failed because the **infrastructure** was unavailable (the record
is fine; a later attempt will succeed) or because of the **record** (poison).

It walks the cause chain and decides by exception TYPE and Postgres SQLSTATE only:
`ConnectException`, `UnknownServiceException` (closed reactive pool), Vert.x/Netty closed-connection
types, `PgException` with SQLSTATE `57P01`, `57P02`, `57P03`, `08000`, `08001`, `08003`, `08004` or
`08006` (`08P01` protocol violation is excluded), and the exact `org.hibernate.HibernateException`
whose message starts with `HR000092:`. It never matches free text, so a record cannot make its own
failure look transient through payload echoed into a message. Parse and validation failures are
never transient.

## How a consumer uses it

Configure the channel with SmallRye's `delayed-retry-topic` failure strategy (nested keys:
`delayed-retry-topic.topics`, `max-retries`, `timeout`) plus an explicit `dead-letter-queue.topic`,
and NACK:

- transient: a plain NACK. The strategy re-publishes the record to the next retry topic, acks the
  original so the partition keeps moving, and consumes it again after the delay encoded in the
  topic name (`_retry_<ms>`). After `max-retries` or `timeout` it goes to the DLQ.
- poison: NACK with an `OutgoingKafkaRecordMetadata` whose topic is the DLQ. The strategy honours
  the override, so the record skips the retries.

Do NOT leave a transiently failed record un-acked. That stops offset commits for the whole
partition and only recovers through a liveness restart, which stalls every other partition on the
pod too.

Each retry topic needs a `KafkaTopic` CR (`components/kafka/kafka-retry-topics.yaml`; topics are not
auto-created) and Read + Write + Describe for the service's KafkaUser. `check-kafka-topics-exist`
and `check-kafka-acl-coverage` enforce both.

Choose `timeout` above a realistic outage window. Past it, records still failing are dead-lettered
and must be replayed by hand, which is safe only because the consumer de-duplicates by a stable id.
audit-service uses 4 hours, and its `05-operations` runbook has the exact replay commands.

audit-service's two consumers are the first users. Other consumers that NACK from a catch-all still
dead-letter transient failures (#17809).
