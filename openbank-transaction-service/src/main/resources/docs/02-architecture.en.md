# Architecture

## C4 — System Context

```mermaid
graph LR
  pay[payment services<br/>sepa / domestic / swift / instant / SO / clearing]
  fx[fx-service]
  agent[agent-service]
  admin[admin-ui]

  bal[(balance-service)]
  led[(ledger-service)]
  audit[audit-service]
  notif[notification-service]

  tx[(transaction-service)]:::svc
  db[(PostgreSQL<br/>openbank_transactions)]
  kafka[(Kafka<br/>transaction.initiated)]

  pay -- "POST /transactions" --> tx
  agent -. "GET search/list (MCP)" .-> tx
  admin -- "GET search/list" --> tx
  tx -- "GET rate" --> fx
  tx -- "hold / debit / credit" --> bal
  tx -- "post / reverse journal" --> led

  tx --> db
  tx -- "outbox → publish" --> kafka
  kafka --> audit
  kafka --> notif

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-transaction-service (Quarkus 3.x, reactive)"
    direction TB
    rest[REST<br/>TransactionResource<br/>ExceptionMappers]
    uc[Application<br/>TransactionService<br/>PaymentSagaOrchestrator<br/>PaymentJournalFactory]
    dom[Domain<br/>Transaction / PaymentSaga<br/>SettlementDateResolver<br/>+ domain events]
    persist[Persistence<br/>PanacheTransactionRepository<br/>PanachePaymentSagaRepository<br/>Reactive Panache]
    outbox["Outbox<br/>TransactionOutboxDispatcher<br/>@Scheduled every 5s"]
    clients[REST clients<br/>LedgerCallGuard / LedgerRestClient<br/>BalanceCoverClient / FxRateClient]
  end

  rest --> uc
  uc --> dom
  uc --> persist
  uc --> outbox
  uc --> clients

  persist -.-> db[(PostgreSQL)]
  outbox -.-> kafka[(Kafka)]
  clients -.-> led[(ledger-service)]
  clients -.-> bal[(balance-service)]
  clients -.-> fx[(fx-service)]
```

## Hexagonal layers

The package structure reflects **ports-and-adapters** (ADR-0002):

```
com.openbank.transaction/
├── domain/                    ◄── core — no framework dependencies
│   ├── model/                 Transaction, TransactionType, TransactionStatus
│   ├── saga/                  PaymentSaga, SagaState (uses libs SagaStateMachine, ADR-0045)
│   ├── settlement/            SettlementDateResolver (value/booking date rules)
│   └── event/                 TransactionInitiated / Completed / Failed
│
├── application/               ◄── use-case orchestration
│   ├── port/in/               TransactionUseCase, commands & queries
│   ├── port/out/              TransactionRepository, PaymentSagaRepository,
│   │                          TransactionOutboxPort, TransactionEventPublisher,
│   │                          BalanceCoverPort, FxRatePort
│   └── usecase/               TransactionService, PaymentSagaOrchestrator, PaymentJournalFactory
│
└── infrastructure/            ◄── adapters
    ├── rest/                  TransactionResource, ExceptionMappers (DTO mapping)
    ├── persistence/           Panache repositories + entities
    ├── outbox/                TransactionOutboxDispatcher (@Scheduled)
    ├── messaging/             LoggingTransactionEventPublisher (Kafka)
    └── client/                LedgerRestClient, LedgerCallGuard, BalanceCoverClient, FxRateClient
```

**Dependency rule:** `domain` ← `application` ← `infrastructure`. Domain code never sees Panache, Kafka, or REST DTOs.

## Payment saga

The orchestrator (`PaymentSagaOrchestrator`) runs the money movement **synchronously** within the initiate request, transitioning a `PaymentSaga` row through a state machine validated by the shared `SagaStateMachine` primitive (ADR-0045).

```mermaid
sequenceDiagram
  participant TS as TransactionService
  participant Saga as PaymentSagaOrchestrator
  participant Bal as balance-service
  participant Led as ledger-service

  TS->>Saga: startSaga(transaction)
  Saga->>Saga: STARTED → PAYMENT_INITIATED
  opt source account present
    Saga->>Saga: → FUNDS_RESERVED
    Saga->>Bal: placeHold(source, baseAmount, TTL 1500s)
  end
  Saga->>Saga: → LEDGER_POSTING
  Saga->>Led: postJournal(idempotencyKey=saga-{id}-ledger)
  opt source account present
    Saga->>Saga: → FUNDS_CAPTURED
    Saga->>Bal: debit(source) + releaseHold
  end
  opt target account present
    Saga->>Bal: credit(target, amount)
  end
  Saga->>Saga: → COMPLETED
  Note over Saga,Led: On a failed posting ask the ledger:<br/>journal stands → COMPLETED<br/>no journal → release hold → COMPENSATED<br/>no answer → ask again, stay PENDING
```

Key invariants:
- **Idempotent entry** — `startSaga` returns the existing saga for a known `idempotencyKey`; the ledger post is keyed `saga-{id}-ledger`.
- **Hold TTL safety net** — a non-branch hold carries a 1500 s TTL, longer than the 10-minute placeHold window plus the 10-minute journal retry window, so balance-service expires it even if `releaseHold` fails and does not free cover while booking can still retry.
- **Compensation only releases the hold** — it runs when the ledger holds no standing journal, so there is no booked money to return. The workflow never reverses a journal.
- An **incoming credit with no source account** skips the fund-reservation legs and posts straight to the ledger.

## Outbox flow

```mermaid
sequenceDiagram
  participant TS as TransactionService
  participant DB as PostgreSQL
  participant D as TransactionOutboxDispatcher
  participant K as Kafka

  TS->>DB: BEGIN TX
  TS->>DB: INSERT INTO transactions
  TS->>DB: INSERT INTO transaction_outbox (TransactionInitiated, PENDING)
  TS->>DB: COMMIT
  Note over TS: saga runs → COMPLETED/FAILED →<br/>second outbox row (Completed/Failed)

  loop @Scheduled every 5s (SKIP if running)
    D->>DB: claimWithTokens(batch 25)
    D->>K: publishWithResilience (CircuitBreaker + Retry + Timeout + Bulkhead)
    D->>DB: markClaimsSent / markClaimFailed
  end
```

**Why outbox:** transactional consistency between the DB write and Kafka publish. At-least-once delivery; the dispatcher wraps each publish in SmallRye Fault Tolerance (`@CircuitBreaker`, `@Retry`, `@Timeout`, `@Bulkhead`) and never lets the scheduler crash.

Outbox v2 (ADR-0327) claims the oldest unsent event per aggregate. Independent aggregates dispatch concurrently. Acknowledgement requires the current claim token, failed sends back off, and exhausted rows move to `DEAD`. Delivery remains at least once and consumers deduplicate by event ID. The v2 cutover quiesces the previous dispatcher before activating the new one.

## Key ports

| Port (application/port/out) | Adapter | Purpose |
|---|---|---|
| `TransactionRepository` | `PanacheTransactionRepository` | persist transaction + outbox row atomically |
| `PaymentSagaRepository` | `PanachePaymentSagaRepository` | saga state persistence |
| `TransactionOutboxPort` / `TransactionOutboxRepository` | `TransactionOutboxRepositoryImpl` | outbox enqueue / dispatch |
| `TransactionEventPublisher` | `LoggingTransactionEventPublisher` | Kafka publish + payload building |
| `BalanceCoverPort` | `BalanceCoverClient` | hold / debit / credit / release on balance-service |
| `FxRatePort` | `FxRateClient` | FX rate for cross-currency settlement |

## Components from `openbank-libs`

| Module | Use here |
|---|---|
| `libs.domain.money.Money` + `CurrencyCode` | amounts, settlement conversion, currency validation |
| `libs.domain.saga.SagaStateMachine` + `SagaTransitionPolicy` | payment saga transition guard (ADR-0045) |
| `libs.api.pagination.CursorPage` / `CursorEncoder` / `PageInfo` | cursor-paginated `listTransactions` |
| `libs.persistence.outbox` | outbox entity / repository primitives |
| `libs.security.Roles` | role constants for `@RolesAllowed` |
| `libs.web.ServiceInfoResource` | `/api/v1/info` build metadata |
| `libs.docs.DocsResource` | **this documentation** (`/q/openbank/docs`) |
| `CommonExceptionMappers` | `IllegalArgumentException`→400, `IllegalStateException`→422 |

## Principles

1. **Aggregate boundary = Transaction** — one transaction, one saga, one reference number.
2. **Synchronous saga, async events** — money movement is request-scoped and consistent; lifecycle events propagate via outbox + Kafka.
3. **No double-entry here** — the GL lives in ledger-service; this service posts and reverses journals through a fault-tolerant client.
4. **Idempotence end-to-end** — caller `idempotencyKey`, unique DB constraint, ledger-post key, compensation refund tag.
5. **Domain purity** — saga transitions and settlement-date rules are pure domain logic, framework-free.

## Scheduled-job heartbeat

The stuck-saga gauge refresh (every 30 s) registers the fleet workflow-liveness heartbeat `stuck-saga-gauge-refresh` (`DomainMetrics.registerWorkflowLiveness`, seeded at startup) and records a success only on its success path: a refresh that stops would freeze `openbank.transaction.sagas.stuck` at its last value, which reads as a healthy count; the heartbeat age is what exposes it. `WorkflowLivenessStale` alerts when the age exceeds twice the expected interval.

## Temporal SDK compatibility

Payment workers use Temporal Java SDK **1.40.0** with immutable Worker Deployment
identities and PINNED workflow behavior (ADR-0355). Other Temporal services remain
on SDK 1.25.1. The shared Kotlin converter and trace propagation are preserved.
This changes deployment configuration: retained workers must be prepared before
updating API replicas, which disable their in-process worker. See
[the rollout guide](temporal-worker-versioning.en.md) and
[replay compatibility](temporal-replay.en.md). SDK downgrade is not routing rollback.
