# Resilience bounds — openbank-billing-service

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
| `account-service` | 2000 | 5000 |
| `balance-service` | 2000 | 5000 |
| `ledger-service` | 2000 | 5000 |
| `product-catalog` | 2000 | 5000 |

## Ledger posting and reversal (ADR-0321)

`LedgerPostingAdapter` applies a two-second timeout per attempt to both legacy
and typed fee postings and reversals. Each method permits three retries with
a 500 ms delay and 100 ms jitter. Its circuit breaker evaluates five calls
at a 50% failure threshold and waits ten seconds before probing again.

The outbox can retry after that inner budget is exhausted. When reconciling
a timeout, look up the original idempotency key before issuing another command.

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


