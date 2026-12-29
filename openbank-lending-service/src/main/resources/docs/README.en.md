# openbank-lending-service — Documentation

> **What it is:** the lending / credit bounded context — loan origination (four-eyes maker-checker), servicing (repayment schedules, accrual-basis interest), collateral registration and IFRS 9 provisioning (ADR-0028). **What it is NOT:** the double-entry book (that's `openbank-ledger-service`); the loan book never owns balances — it posts cash events to the ledger.

This documentation is published directly by the service at the management endpoint `/q/openbank/docs` (Docs-as-Service pattern — see [ADR 0019](../../../../docs/adr/0019-docs-as-service.md)). The admin UI fetches it when rendering the Service Docs page.

## Contents

| Section | Audience | What you'll find |
|---|---|---|
| [01 — Overview](./01-overview.md) | Product, audit, management | What the service does, who calls it, where it sits in the domain |
| [02 — Architecture](./02-architecture.md) | Engineering, tech leads | C4 diagrams, hexagonal layers, outbox flow |
| [03 — API](./03-api.md) | Service developers, integrators | REST contract, four-eyes flow, error model |
| [04 — Data](./04-data.md) | Data, analytics, DBA | Schema, migrations, retention, PII fields |
| [05 — Operations](./05-operations.md) | DevOps, SRE, release engineers | Build, deploy, runbooks, SLO |
| [06 — Compliance](./06-compliance.md) | Compliance, audit, GRC | DORA, GDPR, AML, IFRS 9, EBA mapping |
| [07 — Risk-Model Calibration](./07-risk-model-calibration.md) | Credit risk, model risk, audit | PD/LGD provenance, versioning, calibration replay, honest limits |

## TL;DR

- **Tech stack:** Kotlin / Quarkus 3 LTS / JDK 25 / PostgreSQL 16 / Hibernate Reactive (Panache)
- **Port:** 8126 (app), 8086 (management, root-path `/q`)
- **Persistence:** dedicated database `openbank_lending` (governance schema name `lending_schema`), Flyway migrations V1..V3
- **Outbox:** `lending_outbox` → Kafka topic `openbank.lending.events`
- **Ledger posting:** never mutates balances — posts balanced double-entry journals to `ledger-service` (`POST /api/v1/journals`), build-time gated by `lending.ledger.backend=rest`
- **Auth:** Keycloak OIDC; roles `ROLE_LENDING_OFFICER`, `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN`
- **Money-path:** yes — [approval from one authorized person](../../../../../GOVERNANCE.md) + threat model required (`docs/threat-models/openbank-lending-service.md`)

## Read-only officer dossier

`GET /api/v1/lending/applications/{id}/officer-dossier` returns exact persisted facts, open items and deterministic policy evidence for the credit-officer drafting workflow. It requires an allowed officer role and object-level `lending.read` authorization for the requested application. The endpoint never executes a model, generates a credit decision or changes application state.

## Build-time wiring

- **Four-eyes approval store.** `openbank.approval.store: redis` in `application.yaml` makes libs-runtime's `RedisApprovalStoreProducer` supply the Redis-backed `ApprovalStore`. It is read at build time; removing it removes the bean, and the service then fails `quarkusBuild` instead of silently running without four-eyes. The deployed Redis host comes from `QUARKUS_REDIS_HOSTS` on the workload, never the `localhost` default.
