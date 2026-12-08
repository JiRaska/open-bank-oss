# Operations

## Commitment relays

`ContextAuditCommitmentRelay` and `ContextDisclosureCommitmentRelay` publish audit and disclosure
commitments from their transactional outboxes to Kafka. Each one polls every 5 seconds and is
delayed by 10 seconds after startup. Without the delay, the first tick builds the relay before
SmallRye Reactive Messaging has connected its outgoing channel, and the scheduler logs
`SRMSG00019: Unable to connect an emitter with the channel ...` once per relay on every pod start.

A row that fails to publish is marked `FAILED`, counted in
`openbank_context_audit_outbox_publish_failures_total` (or its disclosure counterpart), and retried
under the same ID after 30 seconds. A row stuck in `DISPATCHING` for 2 minutes is claimed again.
`openbank_context_audit_outbox_pending` reports rows that are not yet `SENT`.

## Database statement timeout

The application role has a 750 ms `statement_timeout` default in the context database, set by
Flyway migration `V14__application_role_statement_timeout.sql`. Request paths tighten or relax it
per transaction with `set_config('statement_timeout', ...)` from `openbank.context.query-timeout-ms`.

The timeout is deliberately **not** a cluster-wide PostgreSQL parameter. A cluster-wide value also
binds the `postgres` superuser that CloudNativePG uses for backups. On the primary,
`pg_backup_stop()` waits for WAL archiving, so the timeout cancelled it
(`canceling statement due to statement timeout`, SQLSTATE 57014), and every base backup taken on
the primary failed.

Rollback: `ALTER ROLE <app role> IN DATABASE <db> RESET statement_timeout;`

## AML service mTLS in production

The production AML REST client uses the named `aml-authority` TLS configuration and the AML service's client-authenticated listener on port 8443. The deployment supplies a client certificate and the private CA trust bundle; TLS 1.3 is required. If AML calls fail after rollout, check the client certificate and CA mount, the production REST-client URL, and the network policy path to that listener together. Local development and tests continue to use their HTTP fixtures; a passing local HTTP test alone does not prove the deployed TLS handshake.


## Concurrent node projections

Node identity is the natural key `(bank_scope, projection_generation, node_key)`.
Projection consumers allocate a fresh internal row identifier through `Ids.newId()` for each
insert attempt. Different channels can therefore project the same node concurrently without
competing on a deterministic primary key before the natural-key conflict handler runs.

An upsert retains the existing row identifier. Source ownership and source-version conditions
still determine which evidence may replace a placeholder or update a node; replay does not
create another node. Stable edge and event identifiers are unchanged. The row identifier is
internal persistence identity, not the graph's public node key.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Held domestic payments (ADR-0374)

The domestic payment projection accepts the status `HELD`: a payment parked by payment admission before anything was sent. It is projected as a payment stage like `RECEIVED` and `VALIDATED`, never as rail evidence. The status vocabulary of this projection is closed and an event outside it is refused and dead-lettered, so a new status of a rail has to be added here before the rail starts emitting it. The rail's `PAYMENT_HELD` case request on the same topic is not a lifecycle event and is ignored.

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

## Trace sampling

Head sampling is `parentbased_traceidratio` with the ratio read from
`OTEL_TRACES_SAMPLER_ARG` (set to 0.1 in the gitops env; 0.1 when unset), so about one
new root trace in ten is exported; a request that arrives with a sampled `traceparent`
stays sampled (#17923, ADR-0077). Alerts and SLOs read the Micrometer HTTP metrics,
which count every request regardless of sampling. Tests always record every span:
`openbank-libs-testing` pins `always_on` for the `test` profile.
