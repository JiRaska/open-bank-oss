# Resilience bounds — openbank-swift-service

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
| `clearing-simulator` | 2000 | 5000 |
| `account-service` | 1000 | 2000 |

## Scheme submissions and status checks

The custom profiles in `SchemeGatewayAdapter` (ADR-0321) give each pacs.008
or pacs.009 submission one 5 s attempt. If the institution transfer outcome
is uncertain, query its status by UETR. That lookup allows two retries with
a 5 s timeout per attempt. A `WebApplicationException` stops retries immediately.

Sanctions screening and AML case creation each allow two retries with the
original idempotency key and a 5 s timeout per attempt.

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


