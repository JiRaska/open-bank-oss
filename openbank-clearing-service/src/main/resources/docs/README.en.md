# openbank-clearing-service — Documentation

> **What it is:** the payment **clearing & settlement** service — it groups individual payments into batches per payment rail, runs settlement cycles, computes net positions per participant, and tracks the lifecycle of each clearing item (PENDING → IN_CLEARING → SETTLED). **What it is NOT:** it does not originate payments (`sepa-payment` / `domestic-payment` / `sepa-instant` / `swift` do), it does not keep balances (`balance-service`), and it does not post double-entry bookings (`ledger-service`).

This documentation is published directly by the service at the management endpoint `/q/openbank/docs` (Docs-as-Service pattern — see [ADR 0019](../../../../docs/adr/0019-docs-as-service.md)). The admin UI fetches it when rendering the Service Docs page.

## Contents

| Section | Audience | What you'll find |
|---|---|---|
| [01 — Overview](./01-overview.md) | Product, audit, management | What the service does, who calls it, where it sits in the domain |
| [02 — Architecture](./02-architecture.md) | Engineering, tech leads | C4 diagrams, hexagonal layers, outbox flow |
| [03 — API](./03-api.md) | Service developers, integrators | REST contract, roles, error model |
| [04 — Data](./04-data.md) | Data, analytics, DBA | Schema, migrations, retention, PII fields |
| [05 — Operations](./05-operations.md) | DevOps, SRE, release engineers | Build, deploy, runbooks, SLO |
| [06 — Compliance](./06-compliance.md) | Compliance, audit, GRC | DORA, GDPR, PSD2, AML mapping |

## TL;DR

- **Tech stack:** Kotlin / Quarkus 3.x / JDK / PostgreSQL 16 / Hibernate Reactive (Panache) + Reactive PG client
- **Port:** 8124 (app HTTP), 8085 (management — health/metrics, root-path `/q`)
- **Persistence:** dedicated PostgreSQL database `openbank_clearing`, Flyway migrations V1..V4
- **Outbox:** `clearing_outbox` → Kafka topic `openbank.clearing.batch.event` (channel `clearing-events-out`); dispatcher polls every 5 s
- **Idempotency:** `Idempotency-Key` accepted as a CORS/allowed header; Redis (Valkey) is wired as a dependency
- **Auth:** Keycloak OIDC; per-operation `@RolesAllowed` (least-privilege); `settle` also `@Authorize` via OPA (advisory)
- **Money-path:** **YES** — this service is in `rules.yaml: money_path_services` ([approval from one authorized person](../../../../../GOVERNANCE.md) + threat model required)

## Agent read contracts

`AgentClearingReadPactConsumerTest` records four read-only Agent interactions: list batches,
get a batch, list its items, and return HTTP 404 for an unknown batch. The committed contract
is `pacts/openbank-agent-service-openbank-clearing-service.json`.
`ClearingPactProviderVerificationTest` loads it from the repository `pacts/` folder and replays
all four interactions against real Quarkus HTTP with seeded Testcontainers infrastructure.
The folder replay requires the JSON: a missing contract must fail verification rather than
produce a successful run with no interactions. Regenerate and commit the JSON together with
consumer changes; keep the folder and broker provider-state handlers aligned.

The separate broker verifier remains conditional on a non-empty `pactbroker.url`; folder
verification needs no broker credentials. The replay checks HTTP and JSON compatibility using
test identities and configured test authorization settings. It does not establish production
OIDC, ownership, or OPA enforcement.

## Test evidence

The advisory `pitest` lane mutates the domain model and runs the domain-model and application-use-case unit suites. `ClearingTraceContractIT` separately verifies trace propagation through real Quarkus HTTP and Testcontainers infrastructure. The 2 GiB forked-test heap prevents repeated Quarkus boots from exhausting the default heap.

## Build-time wiring

- **Four-eyes approval store.** `openbank.approval.store: redis` in `application.yaml` makes libs-runtime's `RedisApprovalStoreProducer` supply the Redis-backed `ApprovalStore`. It is read at build time; removing it removes the bean, and the service then fails `quarkusBuild` instead of silently running without four-eyes. The deployed Redis host comes from `QUARKUS_REDIS_HOSTS` on the workload, never the `localhost` default.
