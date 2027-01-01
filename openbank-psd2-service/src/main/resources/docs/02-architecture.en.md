# Architecture

## C4 — System Context

```mermaid
graph LR
  tpp[TPP<br/>AISP / PISP]
  reg[tpp-registry-service]
  cons[consent-service]
  acc[account-service]
  tx[transaction-service]
  audit[audit-service / TPP webhooks]

  psd2[(psd2-service)]:::svc
  kafka[(Kafka<br/>openbank.psd2.payment.events)]
  redis[(Valkey<br/>idempotency)]
  db[(PostgreSQL<br/>consents, payments, payment_event_outbox)]

  tpp -- "Open Banking v2<br/>QWAC mTLS" --> psd2
  psd2 -- "role check (AISP/PISP)" --> reg
  psd2 -- "validate / create / revoke consent" --> cons
  psd2 -- "read accounts/balances/tx" --> acc
  psd2 -- "payer name" --> party[party-service]
  psd2 -- "ask the PSU / spend the approval" --> sca[sca-service]
  psd2 -- "approved payment / status" --> rails[domestic-payment<br/>sepa-payment<br/>sepa-instant]
  psd2 --> redis
  psd2 -- "outbox → publish" --> db
  db -. "drained by dispatcher" .-> kafka
  kafka --> audit

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-psd2-service (Quarkus 3.x, JDK 25)"
    direction TB
    rest[REST adapters<br/>AisResource / PisResource<br/>ConsentResource / SandboxResource]
    filt[EidasMtlsFilter<br/>AUTHENTICATION priority]
    uc[Application<br/>AccountInformationService<br/>ConsentManagementService<br/>PaymentInitiationService]
    dom[Domain<br/>Open Banking models<br/>PaymentProduct / ConsentStatusOb / …]
    cli[Outbound clients<br/>account / consent / transaction<br/>no fallback values]
    guard[TppAuthorizationGuard<br/>RestClient → tpp-registry]
    outbox["Outbox<br/>PaymentEventOutboxDispatcher<br/>@Scheduled every 5s"]
    msg[Messaging<br/>KafkaPaymentEventPublisher]
    idem[Idempotency<br/>RedisIdempotencyStore]
  end

  filt --> guard
  rest --> uc
  uc --> dom
  uc --> cli
  rest --> idem
  outbox --> msg
  cli -.-> ext[(downstream services)]
  guard -.-> reg[(tpp-registry)]
  msg -.-> kafka[(Kafka)]
  idem -.-> redis[(Valkey)]
  outbox -.-> db[(payment_event_outbox)]
```

## Hexagonal layers

The package layout reflects **ports-and-adapters** (ADR [0002](../../../../docs/adr/0002-hexagonal-architecture-per-service.md)):

```
com.openbank.psd2/
├── domain/                       ◄── core — no framework dependencies
│   └── model/                    ObModels.kt: ObAccount, ObBalance, ObTransaction,
│                                 PaymentInitiation, DomesticCzPayment, SipoPayment,
│                                 ObConsentRequest/Response, PaymentProduct,
│                                 PaymentStatus, ConsentStatusOb
│
├── application/                  ◄── use-case orchestration
│   ├── port/in/                  inbound ports + commands/queries (Psd2UseCases.kt)
│   ├── port/out/                 outbound ports: AccountServiceClient,
│   │                             ConsentServiceClient, TransactionServiceClient,
│   │                             AisAccessLedger
│   └── usecase/                  AccountInformationService, ConsentManagementService,
│                                 PaymentInitiationService (Psd2Services.kt)
│
└── infrastructure/               ◄── adapters
    ├── rest/                     AisResource, PisResource, ConsentResource,
    │   │                         SandboxResource, ExceptionMappers
    │   └── filter/               EidasMtlsFilter (TPP auth)
    ├── client/                   TppRegistryClient, ConsentServiceRestClient, AccountServiceClients, TransactionHistoryClients
    ├── outbox/                   PaymentEventOutboxDispatcher (@Scheduled)
    ├── messaging/                KafkaPaymentEventPublisher
    ├── persistence/              Psd2OutboxEntity, Psd2OutboxRepositoryImpl
    └── idempotency/              IdempotencyConfig (@Produces RedisIdempotencyStore)
```

**Dependency rule:** `domain` ← `application` ← `infrastructure`. The domain layer holds only Open Banking value models and carries no JAX-RS, Kafka or REST-client types.

## TPP authentication flow

```mermaid
sequenceDiagram
  participant T as TPP
  participant F as EidasMtlsFilter
  participant G as TppAuthorizationGuard
  participant R as tpp-registry-service
  participant Res as AIS/PIS/Consent resource

  T->>F: request (verified QWAC client certificate)
  alt no TPP identity
    F-->>T: 401 CERTIFICATE_MISSING
  else
    F->>G: requireAuthorized(tppId, AISP|PISP)
    Note over F,G: role = PISP for /payments, else AISP
    G->>R: GET /api/v1/tpp-registry/check?tppId&role
    alt circuit open / registry error
      F-->>T: 503 SERVICE_UNAVAILABLE
    else not authorized
      F-->>T: 401 CERTIFICATE_INVALID
    else authorized
      F->>Res: set ctx "tppId", continue
      Res-->>T: 2xx
    end
  end
```

Sandbox paths (`open-banking/sandbox/...`) are exempt from the filter and return deterministic fixtures.

## Outbox flow

```mermaid
sequenceDiagram
  participant App as Application
  participant DB as payment_event_outbox
  participant D as PaymentEventOutboxDispatcher
  participant K as Kafka (openbank.psd2.payment.events)

  App->>DB: INSERT (event_id, aggregate_id, event_type, payload, status=PENDING)
  loop @Scheduled every 5s (delayed 5s, SKIP concurrent)
    D->>DB: listProcessable(limit=25)
    D->>K: publishWithResilience(payload) (bulkhead 1, CB, retry, timeout 3s)
    alt success
      D->>DB: markSent(eventId, sent_at)
    else failure
      D->>DB: markFailed(eventId, error)
    end
  end
```

**Why outbox:** transactional consistency between a state change and the Kafka publish; at-least-once delivery with idempotent consumers. The dispatcher swallows scheduler-level exceptions so a transient Kafka outage never crashes the scheduler.

## Resilience model

Every outbound dependency call is wrapped in MicroProfile Fault Tolerance:

| Caller | Pattern | Notable behavior |
|---|---|---|
| `TppAuthorizationGuard` → tpp-registry | timeout 2 s, retry 2, circuit breaker | circuit-open ⇒ `503 SERVICE_UNAVAILABLE` to the TPP |
| `AccountServiceGateway` → account-service | CB + retry + timeout 3 s | no fallback: `503` to the TPP |
| `ConsentServiceGateway` → consent-service | CB + timeout 2–5 s, retry for reads only | no fallback: `503`; `401` only when consent-service itself refuses |
| `ScaServiceGateway` → sca-service | CB + timeout 3 s, no retry | asks the PSU and spends the approval; no fallback: `503` |
| `TransactionServiceGateway` → transaction-service | CB + retry + timeout 5 s | history search only; no fallback |
| `PaymentEventOutboxDispatcher.publishWithResilience` | bulkhead 1, CB, retry, timeout 3 s | protects the Kafka publish path |

These knobs are mirrored in `application.yaml` under `openbank.resilience.*`.

## Components from `openbank-libs`

| Module | Use here |
|---|---|
| `libs.idempotency.IdempotencyStore` / `impl.RedisIdempotencyStore` | replay-safe PIS / consent creation (per-service `@Produces`) |
| outbox plumbing | `Psd2OutboxEntity` / repository / dispatcher conventions |
| docs resource | serves **this documentation** at `/q/openbank/docs` |
| service-info / build-info | `/api/v1/info` build metadata, OpenTelemetry resource attrs |

## Principles

1. **Facade without business data** — it stores only AIS accesses and list cursors.
2. **Consent-gated** — every AIS read and PIS initiation validates consent first; on doubt, deny.
3. **Translate, don't duplicate** — Open Banking models map to internal calls; no second copy of accounts/consents/payments.
4. **Idempotence at the edge** — PIS requires `Idempotency-Key`; consent creation keys on the TPP + `X-Request-ID`.
5. **Fail closed on auth and consent; never fake a payment success.**
