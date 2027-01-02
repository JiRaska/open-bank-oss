# Resilience bounds — openbank-anacredit-service

Operational reference for the declarative resilience configuration seeded in
`application.yaml` by the 2026-10 fleet sweep (billing #1682 convention). The
values below are held by the enforced CI gates `rest-client-timeouts` and
`datasource-pool-self-heal`; loosening them requires an explicit owner decision
in this file's service, not a silent edit.

## REST client timeouts

An unbounded wait on an upstream call is a defect in itself: one slow upstream
holds caller threads until the pool exhausts and the failure surfaces several
services away from its cause.

| Client | Connect | Read | Why |
|---|---|---|---|
| `lending-service` | 2 s | 30 s | the whole loan book in one answer |
| `party-service` | 2 s | 5 s | one party |
| `fx-service` | 2 s | 5 s | one fixing |

All three serve the monthly loan-book capture. A failed read stores nothing; the next day repeats it.

The return calls party too, for the debtor type of a loan that only a late lifecycle fact revealed. When party
fails then, the return answers 502 or 503; repeat it once party is back.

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



## Test JVM heap bound

The forked test JVM runs the service's `@QuarkusTest` suite and, since the
trace-contract IT landed, a second full Quarkus boot (OTel SDK +
Testcontainers) in the same process. On the Gradle default ~512m heap CI died
with `java.lang.OutOfMemoryError` and `QuarkusTestExtension` then hung until
the 10-minute hang-detection timeout killed the executor — measured 2026-11-18
fleet-wide (loyalty, copilot, referral; ADR-0388).

`tasks.test { maxHeapSize = "2g" }` in `build.gradle.kts` bounds it.
Deliberately per-module rather than a fleet default (account-service
reasoning): nothing measures test heap anywhere, so a global bump would be an
unmeasured ratchet across ~50 modules to fix one. A second module OOMing is
the signal to raise the bound in build-logic and count Quarkus boots per
module.
