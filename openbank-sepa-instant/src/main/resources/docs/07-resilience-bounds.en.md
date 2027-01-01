# Resilience bounds — openbank-sepa-instant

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
| `aml-service` | 2000 | 5000 |
| `clearing-simulator` | 2000 | 5000 |
| `fraud-service` | 2000 | 5000 |
| `sanctions-service` | 2000 | 5000 |
| `transaction-service` | 2000 | 5000 |

## Outbox dispatch (ADR-0321, #11604)

`SctInstOutboxDispatcher` admits one scheduled drain at a time per instance
with a 30 s timeout. Its custom publish profile allows up to 16 simultaneous
sends for distinct aggregates (`OutboxDispatch.SEND_CONCURRENCY`). The 3 s
timeout applies to each publish attempt, with up to two retries.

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


