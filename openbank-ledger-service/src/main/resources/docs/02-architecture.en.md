# Architecture

## C4 — System Context

```mermaid
graph LR
  tx[transaction-service]
  fx[fx-service]
  bal[balance-service]
  audit[audit-service]
  admin[admin-ui]

  led[(ledger-service)]:::svc
  db[(PostgreSQL<br/>openbank_ledger<br/>partitioned journal)]
  kafka[(Kafka<br/>openbank.ledger.journal.posted)]

  tx -- "POST /journals<br/>(balanced double entry)" --> led
  led -- "GET ČNB rate" --> fx
  admin -- "GET journals / trial-balance<br/>POST fx-revaluation" --> led

  led --> db
  led -- "outbox → publish" --> kafka

  kafka --> bal
  kafka --> audit
  bal -. "reconciliation reads<br/>GET sub-ledger-balances" .-> led

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-ledger-service (Quarkus 3.33.2, reactive)"
    direction TB
    rest[REST<br/>LedgerResource<br/>FxRevaluationResource]
    uc[Application<br/>LedgerService<br/>FxRevaluationService]
    dom[Domain<br/>JournalEntry / JournalLine / GlAccount<br/>TrialBalance / FxRevaluationPosting<br/>+ domain events]
    persist[Persistence<br/>PanacheJournalRepository<br/>PanacheGlAccountRepository<br/>Hibernate Reactive / Panache]
    outbox["Outbox<br/>LedgerOutboxDispatcher<br/>@Scheduled every 5s"]
    sched[Schedule<br/>FxRevaluationScheduler<br/>JournalPartitionMaintainer]
    fxcli[FX client<br/>FxServiceClient<br/>FxServiceCnbRateAdapter]
  end

  rest --> uc
  uc --> dom
  uc --> persist
  uc --> outbox
  uc --> fxcli
  sched --> uc

  persist -.-> db[(PostgreSQL)]
  outbox -.-> kafka[(Kafka)]
  fxcli -.-> fxsvc[fx-service]
```

## Request fingerprint mapper compatibility

Journal-history and pension-book reconciliation adapters use the Jackson 3 mapper type required by the shared `RequestFingerprints` API. All CDI-injected mappers in ledger use cases, persistence and outbox publishing use the same container type. JSON canonicalization inputs, event payloads and fingerprint behavior are unchanged.

## Hexagonal layers

The directory structure reflects **ports-and-adapters** (ADR-0002):

```
com.openbank.ledger/
├── domain/                    ◄── core — no framework dependencies
│   ├── model/                 JournalEntry, JournalLine, GlAccount, TrialBalance,
│   │                          FxConversionPosting, FxRevaluationPosting
│   └── event/                 JournalPosted, JournalReversed, FxRevalued
│
├── application/               ◄── use-case orchestration
│   ├── port/in/               LedgerPorts (LedgerUseCase), FxRevaluationPorts
│   ├── port/out/              GlAccountRepository, JournalRepository,
│   │                          LedgerOutboxRepository, CnbRateProvider
│   └── usecase/               LedgerService, FxRevaluationService
│
└── infrastructure/            ◄── adapters
    ├── rest/                  LedgerResource, FxRevaluationResource, ExceptionMappers
    ├── persistence/           Panache*Repository, JournalEntities, LedgerOutboxEntity
    ├── outbox/                LedgerOutboxDispatcher (scheduled drain)
    ├── messaging/             KafkaLedgerOutboxEventPublisher
    ├── client/                FxServiceClient, FxServiceCnbRateAdapter
    ├── partition/             JournalPartitionMaintainer, HibernatePartitionExecutor
    └── schedule/              FxRevaluationScheduler
```

**Dependency rule:** `domain` ← `application` ← `infrastructure`. Domain code never sees Hibernate, Kafka, or REST DTOs. The double-entry invariant lives entirely in `JournalEntry` (`validateBalance()` runs in the aggregate `init`).

## Key ports

| Port (direction) | Adapter | Purpose |
|---|---|---|
| `LedgerUseCase` (in) | `LedgerService` | post/reverse/query journals, trial & sub-ledger balances |
| `FxRevaluationUseCase` (in) | `FxRevaluationService` | daily mark-to-ČNB revaluation |
| `JournalRepository` (out) | `PanacheJournalRepository` | persist/read journal entries + lines |
| `GlAccountRepository` (out) | `PanacheGlAccountRepository` | chart-of-accounts lookups by code/id |
| `LedgerOutboxRepository` (out) | `LedgerOutboxRepositoryImpl` | enqueue + claim outbox rows |
| `CnbRateProvider` (out) | `FxServiceCnbRateAdapter` (→ `FxServiceClient`) | statutory ČNB FX fixing |

## Outbox flow

```mermaid
sequenceDiagram
  participant TX as transaction-service
  participant R as LedgerResource
  participant S as LedgerService
  participant DB as PostgreSQL
  participant D as LedgerOutboxDispatcher
  participant K as Kafka

  TX->>R: POST /journals (idempotencyKey, balanced lines)
  R->>S: postJournal(command)
  S->>S: JournalEntry.validateBalance() (per currency)
  S->>DB: BEGIN TX
  S->>DB: check/insert ledger_idempotency
  S->>DB: INSERT journal_entries + journal_lines (POSTED)
  S->>DB: INSERT ledger_outbox (JournalPosted, status=PENDING)
  S->>DB: COMMIT
  R-->>TX: 201 Created (journal id)

  loop @Scheduled every 5s (SKIP overlap, replicas=1)
    D->>DB: claim up to 25 processable rows
    D->>K: publishResilient → openbank.ledger.journal.posted
    D->>DB: markSent / markFailed (bounded → DEAD)
  end
```

**Outbox (ADR-0050, ADR-0327).** The journal and its outbox row commit in one PostgreSQL
transaction. The relay claims one head per aggregate and publishes independent aggregates
concurrently. A publish acknowledgement can change a row only while its claim token owns
the row. Failures back off and reach `DEAD` at the attempt cap. Kafka delivery is at least
once, with the event ID available for consumer deduplication. The scheduler skips overlapping
ticks within each replica and runs on the Vert.x event loop. The cutover quiesces the earlier
dispatcher before V2 sends begin.

## Partition lifecycle

`journal_entries` is RANGE-partitioned by `entry_date` (one partition per calendar year + a DEFAULT catch-all). The `JournalPartitionMaintainer` rolls the horizon forward (`future-years: 2`) and, in DETACH-only/dry-run mode by default, manages retention (`retention-years: 10`). Every lifecycle action is written to the immutable `partition_lifecycle_audit` table. DROP is destructive and gated behind a deliberate, archived operator flag flip.

## Components from `openbank-libs`

| Module | Use here |
|---|---|
| `libs.domain.money.Money` + `CurrencyCode` | per-line and base amounts, currency-safe arithmetic |
| `libs.domain.event.DomainEvent` | base for JournalPosted / JournalReversed / FxRevalued |
| `libs.api.pagination.CursorPage` | cursor-paginated journal listing |
| `libs.security.Roles` | typed role constants for `@RolesAllowed` |
| `libs.web.ServiceInfoResource` | `/api/v1/info` build metadata |
| `libs.docs.DocsResource` | **this documentation** (`/q/openbank/docs`) |

## Principles

1. **Aggregate boundary = JournalEntry** — a posting is atomic and balances within each currency before it can exist (`init` invariant).
2. **Immutability + reversal-only correction** — a POSTED entry is never mutated; a mistake is fixed by a balanced reversal that links back via `reversal_of`.
3. **Per-currency balancing (ADR-0025)** — cross-currency events self-balance by routing through per-currency FX position accounts; never a base-currency cross-sum.
4. **Ledger is golden, balance is projection (ADR-0039)** — the ledger owns truth; `balance-service` reconciles against it.
5. **No remote calls inside the write TX** — Kafka publish is async via outbox; ČNB rate fetch happens in the revaluation use case, not in the journal write path.

### Branch loan disbursement

The bank journal carries an optional, immutable establishment dimension. Finance registers the
branch book before Lending can use it. The named Lending client submits the establishment on the
disbursement journal. The same transaction commits the journal, its lines and the idempotency
receipt. A replay must match the original book and financial terms. A reversal inherits the book.
Centrally posted borrower cash uses the existing Transaction credit reference. The branch dimension
on the loan journal preserves attribution while the bank-wide journal continues to include it.

### Branch-book events and control snapshot (ADR-0380 B2)

JournalPosted, JournalReversed and AccountBookedChanged carry the immutable parent branchBookId; the historical
booked-change replay uses that same persisted value. `GET /api/v1/journals/branch-books?bankId=...&asOf=...` reads
one SQL snapshot of BUSINESS posted/reversed journals: native-currency deposit-control totals and base-currency
trial-balance amounts per book. Null book is explicitly unattributed, never guessed as a home establishment.
The bank scope covers this reference implementation's single legal bank; a registry containing multiple banks
refuses the read because legacy null-book journals have no truthful bank dimension. Registered books cannot be
moved to a different bank/country. Reader-first deployment and rollback retain the registry and journal evidence.
