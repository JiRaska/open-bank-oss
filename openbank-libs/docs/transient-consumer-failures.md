# Transient consumer failures are held, not dead-lettered

`com.openbank.libs.messaging.TransientInfrastructureFailure` tells a Kafka consumer whether a failed
record failed because the **infrastructure** was unavailable (the record is fine; a redelivery will
succeed) or because of the **record** (poison; dead-letter it).

- `isTransient(failure)` walks the cause chain and decides by exception TYPE and Postgres SQLSTATE
  only: `ConnectException`, `UnknownServiceException` (closed reactive pool), Vert.x/Netty
  closed-connection types, `PgException` with SQLSTATE `57P01`, `57P02`, `57P03`, `08000`, `08001`,
  `08003`, `08004` or `08006` (`08P01` protocol violation is excluded), and the exact
  `org.hibernate.HibernateException` whose message starts with `HR000092:`. It never matches free
  text, so a record cannot make its own failure look transient through payload echoed into a
  message. Parse and validation failures are never transient.
- `shouldHold(failure, recordTimestamp, now, maxHoldAge)` additionally bounds the hold by the
  record's Kafka timestamp, which survives restarts. A record with no timestamp, or older than
  `maxHoldAge`, is dead-lettered.

A consumer that holds a record leaves it un-acked and un-nacked. The throttled commit strategy then
cannot commit past it; after `throttled.unprocessed-record-max-age.ms` the channel reports unhealthy
on the liveness check and the pod restarts (or, at shutdown, the partition moves), and the record is
redelivered from the last committed offset together with every record after it. A consumer may only
hold records if it is idempotent on redelivery.

audit-service's two consumers are the first users. Other consumers that NACK from a catch-all still
dead-letter transient failures (#17809).
