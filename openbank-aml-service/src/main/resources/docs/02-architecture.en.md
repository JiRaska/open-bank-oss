# Architecture

## C4 — System Context

```mermaid
graph LR
  admin[admin-ui<br/>compliance cockpit]
  party[party-service]
  pay[payment services<br/>sepa/instant/domestic/swift]
  audit[audit-service]

  aml[(aml-service)]:::svc
  db[(PostgreSQL<br/>db: openbank_aml)]
  kafkaOut[(Kafka<br/>openbank.aml.events)]
  kafkaIn[(Kafka<br/>openbank.party.events)]
  redis[(Valkey<br/>idempotency)]

  admin -- "POST /aml/cases<br/>PUT .../decision" --> aml
  pay -- "POST /aml/cases<br/>(screening gate)" --> aml
  party -- "PARTY_CREATED" --> kafkaIn
  kafkaIn --> aml

  aml --> db
  aml -- "outbox → publish" --> kafkaOut
  aml --> redis

  kafkaOut --> party
  kafkaOut --> audit

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-aml-service (Quarkus 4.0.1, reactive)"
    direction TB
    rest[REST<br/>AmlCaseResource<br/>ExceptionMappers]
    consumer[Kafka in<br/>PartyEventConsumer]
    uc[Application<br/>AmlCaseService]
    dom[Domain<br/>AmlCase + state machine<br/>+ domain events]
    persist[Persistence<br/>AmlCaseRepositoryImpl<br/>Hibernate Reactive / Panache]
    outbox["Outbox<br/>AmlOutboxDispatcher<br/>@Scheduled every 5s"]
    pub[Kafka out<br/>KafkaAmlOutboxEventPublisher]
    idem[Idempotency<br/>RedisIdempotencyStore]
  end

  rest --> uc
  consumer --> uc
  uc --> dom
  uc --> persist
  persist --> outbox
  outbox --> pub
  rest --> idem

  persist -.-> db[(PostgreSQL)]
  pub -.-> kafka[(Kafka)]
  idem -.-> redis[(Valkey)]
```

## Hexagonal layers

The package structure reflects **ports-and-adapters**:

```
com.openbank.aml/
├── domain/                    ◄── core — no framework dependencies
│   ├── model/                 AmlCase, AmlCaseStatus, ScreeningType, AmlRiskLevel
│   └── event/                 AmlCaseCreatedEvent, AmlCaseStatusChangedEvent
│
├── application/               ◄── use-case orchestration
│   ├── port/in/               AmlCaseUseCase + commands/queries
│   ├── port/out/              AmlCaseRepository, AmlOutboxPort
│   └── usecase/               AmlCaseService
│
└── infrastructure/            ◄── adapters
    ├── rest/                  AmlCaseResource, DTOs, ExceptionMappers
    ├── kafka/                 PartyEventConsumer (in), KafkaAmlOutboxEventPublisher (out)
    ├── outbox/                AmlOutboxDispatcher (scheduled)
    ├── persistence/           AmlCaseEntity, AmlOutboxEntity, mappers, repository impls
    ├── idempotency/           IdempotencyConfig (@Produces RedisIdempotencyStore)
    └── authz/                 AuthzProducer (OPA PDP, ADR-0034)
```

**Dependency rule:** `domain` ← `application` ← `infrastructure`. Domain code never sees JPA, Kafka, or REST DTOs. The case state machine (`AmlCase.transitionTo` / `canTransitionTo`) lives entirely in the domain layer.

Quarkus 4 injects Jackson 3 into the idempotent case-creation boundary and the count-shadow epoch store. Vert.x 5 exposes the PostgreSQL client as the generic mutiny `Pool`; SQL statements, idempotency fingerprints and stored JSON envelopes are unchanged.

## Case state machine

```mermaid
stateDiagram-v2
  [*] --> OPEN: LOW / MEDIUM risk
  [*] --> UNDER_REVIEW: HIGH / CRITICAL risk
  OPEN --> UNDER_REVIEW
  OPEN --> ESCALATED
  OPEN --> CLEARED
  OPEN --> BLOCKED
  UNDER_REVIEW --> ESCALATED
  UNDER_REVIEW --> CLEARED
  UNDER_REVIEW --> BLOCKED
  ESCALATED --> UNDER_REVIEW
  ESCALATED --> CLEARED
  ESCALATED --> BLOCKED
  CLEARED --> [*]
  BLOCKED --> [*]
```

Invariants enforced in the domain: a terminal state (`CLEARED`/`BLOCKED`) cannot transition; `decidedBy` is mandatory on every transition; `decisionReason` is mandatory when transitioning to `BLOCKED`.

## Outbox flow (ADR-0050)

```mermaid
sequenceDiagram
  participant C as Client / Consumer
  participant R as AmlCaseResource
  participant S as AmlCaseService
  participant DB as PostgreSQL
  participant D as AmlOutboxDispatcher
  participant P as KafkaAmlOutboxEventPublisher
  participant K as Kafka

  C->>R: POST /aml/cases (Idempotency-Key)
  R->>S: createCase(...)
  S->>DB: BEGIN TX
  S->>DB: INSERT INTO aml_cases
  S->>DB: INSERT INTO aml_outbox<br/>(event=aml.case.created.v1, status=PENDING)
  S->>DB: COMMIT
  R-->>C: 201 Created

  loop @Scheduled every 5s (SKIP overlap, replicas:1)
    D->>DB: SELECT processable FROM aml_outbox (batch 25)
    D->>P: publishResilient(entry)
    P->>K: send to openbank.aml.events<br/>key=aggregateId, headers ce-id/idempotency-key/ce-type
    D->>DB: UPDATE aml_outbox SET status=SENT (or markFailed)
  end
```

**Why outbox:** transactional consistency between the DB write and the Kafka publish. The dispatcher is the **single writer** — `concurrentExecution = SKIP` prevents in-JVM overlap and the Deployment is pinned to `replicas: 1`; entries are processed sequentially to preserve per-aggregate ordering. Per-row publish failures are isolated (recover → `markFailed`) so one bad row never aborts the batch; repeated failures are bounded by a DEAD transition (ADR-0050 N5). The publisher wraps the send in MicroProfile Fault Tolerance (`@Bulkhead`, `@CircuitBreaker`, `@Retry`, `@Timeout`).

For `aml.case.created.v1` with `HIGH` or `CRITICAL` risk, the same durable outbox row also fans out to `openbank.oversight-triggers` (ADR-0031 D9). The wake-up body contains only `sourceService` and `occurredAt`; the original `ce-id`/`ce-type` headers preserve correlation. Customer references, party IDs, names and alert details are not copied to the oversight topic. LOW/MEDIUM cases and later status changes remain on `openbank.aml.events` only.

## Inbound event flow

`PartyEventConsumer` (`@Incoming("party-events-in")`) reads `openbank.party.events`, filters `eventType == PARTY_CREATED` and `partyType == INDIVIDUAL`, and opens a `CUSTOMER_ONBOARDING` case with idempotency key `"<partyId>:CUSTOMER_ONBOARDING"` (redelivery-safe). In the **sandbox only** (`openbank.aml.auto-clear=true`, default `false`) it then auto-clears the case so the party clears the AML key of the activation gate without an analyst. Production keeps the four-eyes decision endpoint as the only path to a terminal state. The consumer is poison-pill safe: failures are logged and acked.

For held payments, the case detail includes evidence fields from screening steps with a
`DECIDED` or `UNAVAILABLE` outcome. The matched entity comes from the first evidence field
whose name ends in `_matched_entity`; a blank value is omitted.

## Key ports

| Port | Direction | Adapter |
|---|---|---|
| `AmlCaseUseCase` | in | `AmlCaseService`, called by `AmlCaseResource` and `PartyEventConsumer` |
| `AmlCaseRepository` | out | `AmlCaseRepositoryImpl` (Hibernate Reactive / Panache) |
| `AmlOutboxPort` | out | `AmlOutboxRepositoryImpl` + `AmlOutboxDispatcher` |
| `IdempotencyStore` | out | `RedisIdempotencyStore` (openbank-libs) |
| `PolicyDecisionPoint` | out | `OpaSidecarPolicyDecisionPoint` (openbank-libs, via `AuthzProducer`) |

## Components from `openbank-libs`

| Module | Use here |
|---|---|
| `libs.idempotency.IdempotencyStore` + `RedisIdempotencyStore` | edge idempotency on `POST` |
| `libs.authz.Authorize` + `PolicyDecisionPoint` | `@Authorize` on the decision endpoint, OPA PDP |
| `libs.api.error.ApiError` / `ErrorCode` | unified error model in `ExceptionMappers` |
| `libs.web.ServiceInfoResource` | `/api/v1/info` (build metadata) |
| `libs.docs.DocsResource` | **this documentation** (`/q/openbank/docs`) |

## Principles

1. **Aggregate boundary = AmlCase** — case transitions are atomic; the aggregate and its domain event commit together via the outbox.
2. **Domain events first** — every state change emits a versioned domain event (`...v1`).
3. **No remote calls in TX** — synchronous within request/response, async via outbox + Kafka.
4. **Idempotence at edge** — `Idempotency-Key` on `POST`, plus a unique per-case `idempotency_key` column.
5. **Four-eyes for terminal decisions** — sandbox auto-clear is feature-flagged off; production requires an explicit analyst decision.

## Shared case severity (ADR-0353)

`AmlRiskLevel` is a typealias of `AmlCaseSeverity` from `openbank-libs-fincrime`, the one declaration the payment rails also use when they open a case. The values (`LOW`, `MEDIUM`, `HIGH`, `CRITICAL`) and the `aml_cases.risk_level` column are unchanged. The scale rates the alert, not the customer: the customer risk rating is kyc-service's and is never derived from it.

## Account-service read (ADR-0319)

The party-resolution sweep reads `GET /api/v1/accounts/{accountId}` through the client generated from account-service's own `openapi.yaml` (`openbank-client-account`), via its `AccountClient` facade. A 404 resolves to no owner silently; any other failure is logged and also resolves to no owner, so the row is retried on the next sweep.

## Jackson mapper boundary

All CDI-injected mappers in case services, monitoring loaders and scheduler, Kafka consumers and the outbox publisher use Jackson 3 (`tools.jackson.databind.ObjectMapper`), as required by Quarkus 4. The isolated account-ownership Pact client retains Jackson 2; payload shapes and event contracts are unchanged.
