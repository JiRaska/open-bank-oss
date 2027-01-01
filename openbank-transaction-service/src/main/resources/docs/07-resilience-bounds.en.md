# Resilience bounds — openbank-transaction-service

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
| `balance-service` | 2000 | 3000 |
| `fx-service` | 2000 | 3000 |
| `ledger-service` | 2000 | 3000 |

## Ledger call budgets (ADR-0321)

`LedgerCallGuard` applies a two-second timeout per attempt. Journal and booked
journal posts permit three retries with a 500 ms delay and 100 ms jitter.
Each breaker evaluates five calls at a 50% failure threshold and waits ten
seconds before probing again. Branch payments use the same retry timing
without those journal breakers.

Journal lookup and reversal allow two retries at 300 ms. Refund posting leaves
retries to the workflow so it can distinguish a refusal from an uncertain
outcome. Check the original posting key before replaying a timed-out operation.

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


