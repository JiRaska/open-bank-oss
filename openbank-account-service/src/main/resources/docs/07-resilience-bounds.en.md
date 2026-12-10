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
unrestricted answer. Recovery requires the failed read or barrier write to succeed on retry; do
not acknowledge or replay a record manually merely to clear an outage.

V41 and V42 are additive migrations. Rollback requires stopping snapshot consumers and projection
readers before reverting the image; schema drops are a separate operational action documented in
the migration headers.


