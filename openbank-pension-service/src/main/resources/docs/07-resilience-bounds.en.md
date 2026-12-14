# Resilience bounds — openbank-pension-service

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
| `pension-fund-service` | 2000 | 5000 |
| `product-catalog` | 2000 | 5000 |

## Reference annuity partner response lifecycle

`ReferenceRestAnnuityAdapter` uses the JDK HTTP client for the reference annuity
partner protocol. It rejects non-success HTTP statuses without collecting their
response bodies or waiting for their end. The existing status exception remains
the caller-visible result. A transport failure on a successful response remains
a transport failure; status handling is scoped to each request.

Cancellation of the calling coroutine, including its deadline, cancels the
original HTTP exchange and propagates cancellation. This aborts the local exchange;
it does not prove that the partner rolled back a command. Consult the existing
partner status/reconciliation flow before any retry. The adapter adds no retry.
Existing request timeouts, credential sourcing, redirect policy and idempotency
headers are unchanged.

Successful responses retain the existing JSON parsing contract. This change does
not introduce a response-size or offer-count limit: those bounds require a
separate partner protocol decision. The inbound request limit is not an outbound
response budget. Loopback integration tests exercise held declared/chunked error
bodies, cancellation, concurrent response isolation and valid responses larger
than 8 MiB; they do not establish deployed partner behavior.

## Reactive datasource pool self-heal

Quarkus leaves `idle-timeout` / `max-lifetime` / `max-size` off by default, so a
transient DB blip that poisons pooled connections wedges the service until a pod
restart — with every health probe green (billing #1682: ~8h unreachable against a
healthy DB). These bounds make the pool discard suspect connections on its own.

- `idle-timeout` evicts a dead idle connection within the cleaner period.
- `max-lifetime` is the hard ceiling on how long any wedge can survive.
- `max-size` bounds a reconnect storm.

Configured values:

- `idle-timeout: 60S`
- `max-lifetime: 30M`
- `max-size: 20`

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Pension state gauges

The scheduler counts groups of measurements after publication. If a later
group fails to refresh, the scheduler records a degraded outcome and
preserves the timestamp of the last successful run.

## Scheduled payout launches

The scheduler counts newly accepted workflow starts. An already-running
workflow requires no new launch. A later failure preserves the count of
earlier launches and leaves the last successful run timestamp unchanged.

## Unplaced subscription sweep

The scheduler counts orders associated with their contribution records.
A retryable failure leaves the last successful run timestamp unchanged.
