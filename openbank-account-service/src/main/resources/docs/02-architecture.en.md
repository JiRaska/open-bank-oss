# Architecture

## C4 — System Context

```mermaid
graph LR
  admin[admin-ui]
  party[party-service]
  kyc[kyc-service]
  bal[balance-service]
  led[ledger-service]
  pay[payment-services]
  audit[audit-service]
  notif[notification]

  acc[(account-service)]:::svc
  db[(PostgreSQL<br/>schema: account)]
  kafka[(Kafka<br/>account.events.v1)]
  redis[(Valkey<br/>idempotency)]

  admin -- "POST/GET /accounts" --> acc
  party -. "ownerPartyId lookup" .-> acc
  pay -- "GET /accounts/{id}<br/>(validate IBAN+status)" --> acc
  kyc -. "AccountOpened consumer" .-> kafka

  acc --> db
  acc -- "outbox → publish" --> kafka
  acc --> redis

  kafka --> bal
  kafka --> led
  kafka --> audit
  kafka --> notif

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-account-service (Quarkus 4.0.1)"
    direction TB
    rest[REST<br/>AccountResource<br/>AuthorizationResource]
    uc[Application<br/>AccountService<br/>AuthorizationService]
    dom[Domain<br/>Account / Authorization / Balance<br/>+ domain events]
    persist[Persistence<br/>AccountRepositoryImpl<br/>JPA / Panache]
    outbox[Outbox<br/>AccountOutboxDispatcher<br/>polls every 500ms]
    idem[Idempotency<br/>RedisIdempotencyStore]
  end

  rest --> uc
  uc --> dom
  uc --> persist
  uc --> outbox
  rest --> idem

  persist -.-> db[(PostgreSQL)]
  outbox -.-> kafka[(Kafka)]
  idem -.-> redis[(Valkey)]
```

## Hexagonal layers

The directory structure reflects **ports-and-adapters**:

```
com.openbank.account/
├── domain/                    ◄── core — no framework dependencies
│   ├── model/                 Account, AccountAuthorization, AccountBalance
│   ├── event/                 AccountOpened, AccountFrozen, …
│   ├── repository/            AccountRepository (port)
│   └── service/               domain logic (state transitions, invariants)
│
├── application/               ◄── use-case orchestration
│   ├── port/                  inbound / outbound ports
│   └── usecase/               AccountService, AuthorizationService
│
└── infrastructure/            ◄── adapters
    ├── rest/                  JAX-RS resources, DTO mapping
    ├── persistence/           AccountRepositoryImpl (JPA/Panache)
    ├── outbox/                AccountOutboxDispatcher (scheduled)
    ├── messaging/             Kafka producer
    ├── idempotency/           Redis adapter
    └── config/                @Produces beans
```

**Dependency rule:** `domain` ← `application` ← `infrastructure`. Domain code never sees JPA, Kafka, or REST DTOs.

The Quarkus 4 container injects Jackson 3 (`tools.jackson.databind.ObjectMapper`) into REST and delegation-event adapters. Their JSON wire contracts are unchanged; isolated test fixtures that still exercise Jackson 2 clients retain Jackson 2 explicitly.

## Outbox flow

```mermaid
sequenceDiagram
  participant C as Client
  participant R as AccountResource
  participant S as AccountService
  participant DB as PostgreSQL
  participant D as AccountOutboxDispatcher
  participant K as Kafka

  C->>R: POST /accounts (Idempotency-Key)
  R->>S: openAccount(...)
  S->>DB: BEGIN TX
  S->>DB: INSERT INTO account
  S->>DB: INSERT INTO account_outbox<br/>(event=AccountOpened, status=PENDING)
  S->>DB: COMMIT
  R-->>C: 201 Created

  loop every 500ms
    D->>DB: SELECT FROM account_outbox WHERE status=PENDING LIMIT 100
    D->>K: publish to openbank.account.events.v1
    D->>DB: UPDATE account_outbox SET status=PUBLISHED
  end
```

**Why outbox:** transactional consistency between the DB write and Kafka publish. At-least-once delivery, idempotent consumers.

## Components from `openbank-libs`

| Module | Use here |
|---|---|
| `libs.domain.account.Iban` | IBAN validation + normalization |
| `libs.domain.money.Money` + `CurrencyCode` | values for initial balance, limits |
| `libs.domain.identifiers.AccountId` | typesafe ID instead of UUID |
| `libs.idempotency.IdempotencyStore` | Redis-backed implementation |
| `libs.persistence.outbox` | OutboxEntity, OutboxRepository, OutboxDispatcherBase |
| `libs.security.BootstrapVerifier` — ⬜ **not consumed, does not exist** | **Nothing.** This class is not in `openbank-libs` and never was (`git grep BootstrapVerifier -- '*.kt'` returns 0); ADR-0017 prescribes it and its own delivery note records that it was not shipped. Dev passwords are kept out of prod by ESO/OpenBao `secretKeyRef` injection (ADR-0007), not by libs code (#8426) |
| `libs.web.ServiceInfoResource` | `/api/v1/info` (build metadata) |
| `libs.docs.DocsResource` | **this documentation** (`/q/openbank/docs`) |
| `libs.util.BuildInfo` | runtime tech-stack snapshot |

## Principles

1. **Aggregate boundary = Account** — operations on an account are atomic; authorizations are child entities.
2. **Domain events first** — every state change emits a domain event; infrastructure serializes it.
3. **No remote calls in TX** — everything synchronous within request-response, async via outbox + Kafka.
4. **Idempotence at edge** — mandatory `Idempotency-Key` on all POST/PUT, deduplication in Redis.
5. **PII minimisation** — IBAN is PII (GDPR), masked in logs (`libs.security.PiiMask.maskIban`).

## Ownership-verification projection (ADR-0335 D2)

`POST /api/v1/accounts/ownership-verifications` (action `account.verifyOwnership`) takes
`{iban, partyId}` in the body and answers only `{owned, active}`, plus `accountId` when `owned` is
true. An unknown IBAN and another party's IBAN both answer `owned=false`, so the endpoint is not an
existence oracle. Its declared callers are pension-service and sdd-service; neither holds
`account.read`.

## Delegation authority facts (ADR-0375 D1)

`GET /api/v1/accounts/{accountId}/delegation/authority-facts` (action `account.read`) answers with
the ACTIVE, in-window, ACCOUNT-scoped grants a party holds over the account: grant id, grantor,
capabilities, validity window.

It sits next to `delegation/payment-authorization`, which answers the whole question, and the
difference is the point. That endpoint hard-codes `PAYMENT_ONLY`, which is right for the edge
pre-flight it was built for and structurally wrong for a payment rail's admission chain: the
chain's authority step is a pure function whose **capability is an argument**, so a rail asking
about the capability its own action names cannot be served by a fixed verdict. Handing over the
facts lets one pure kernel (`DelegatedDebitAuthority` in `openbank-libs-fincrime`) serve every rail.

Ownership is applied here and cannot be pushed to the caller: a projection row keyed on
(accountId, granteePartyId) alone is authority in itself, and the caller does not know the account's
owner. Resource type is pinned to `ACCOUNT`, so a `SAVINGS_GOAL` grant is never read as account
authority.

An unknown account answers `200` with an empty list, never `404` — a distinguishable not-found would
make the endpoint an existence oracle for other people's accounts.

**Stated gap.** These are grants only. The legacy `account_authorizations` arm that
`authorizeDelegatedPayment` still ORs in is not represented, so a party permitted solely by a legacy
row is absent from these facts. That divergence is already measured by the dual-run disagreement
counter rather than being discovered later from a refusal.

### The owner travels with the grants

The response carries `ownerPartyId` alongside the grants. The authority decision compares the actor
with the account owner *before* it consults any grant, so both must come from one snapshot: a caller
that resolved the owner through a separate lookup could decide the owner case against one read while
its own write-time proof compares another, and nothing observes the window between them. It also
removes a round trip from a path that already calls this service more than once per delegated
payment. `ownerPartyId` is null exactly when the account is unknown — where `grants` is empty too,
so the pair stays indistinguishable from an existing account with no grant for the party.

## Delegation grant projection (ADR-0232 D3, ADR-0375 D2)

`DelegationEventConsumer` keeps this service's own compacted projection of the `delegation-events`
stream, so an account operation decides a delegated caller's authority locally and never calls
delegation-service on the request path.

The envelope is no longer parsed here. `com.openbank.libs.delegation.DelegationGrantEventDecoder`
decodes it, `DelegationGrantEvents.ENABLING` / `DISABLING` classify the effect, and this consumer
keeps only the part that is genuinely local: which fields of the grant it stores, and what it does
with a record the decoder rejects. A `null` decode is a poison pill, not an empty grant.

One field stays at the use site on purpose: a grant arriving with no `approvalPolicy` is stored as
`APPROVAL_POLICY_SOLO`. That default is this service's reading of a missing value, not a property of
the wire format, so it does not belong in the shared decoder.

Before the shared decoder, the first nine lines of this consumer were character-for-character
identical to card-issuance-service's. Both were green and nothing compared them, so a producer-side
rename would have silently stopped one projection from matching — which leaves a revoked grant
enforceable.

### Offering market scope (ADR-0380)

The Czech domestic route checks the offering market countries returned with the published
product revision. A foreign-only offering is refused before account creation. Pending accounts
with a product revision pin recheck the current offering scope before activation. Legacy
unscoped catalogue responses and historical pending accounts without a pin retain the existing
domestic route. This check does not activate FOS or branch sales.

### Passport operation recovery (ADR-0380)

A passport opening accepts a grant reference. The catalogue verifies subject evidence against
the approved grant. Account-service persists the operation ID, exact request fingerprint, account ID,
pinned revision and screened opening details before asking catalogue to consume. After a crash or
lost acknowledgement, a scheduler checks for the exact consumed receipt and writes the pending
account through the same account, pocket, idempotency and outbox transaction. That transaction also
clears the queued details. Recovery can finish an already-consumed operation after revocation.

If the original call stopped before consumption, the scheduler reads the current party record for
the original ID, screens the registered name with a new screening attempt and asks catalogue to
admit the same operation. A missing, closed, merged or suspended party, an inconclusive or blocking
screening result, and catalogue refusal all prevent the account write. The request retains its
original grant, party, revision, fingerprint and account ID. The catalogue checks current evidence
and orders consumption against revocation. The recovery queue stores no holder name. Recovered
accounts leave the optional cached display name empty. Existing V35 intents need a matching caller
retry before they have enough information for automatic recovery.

Activation derives its grant from the persisted opening. It gets a separate operation ID
bound to the pending account version. Its state transition and status event commit together.
Redelivery of the existing onboarding event, or a repeat of the activation request, resumes
the operation after a failed account write. Existing domestic accounts follow their usual
route. Branch booking requires its own approved route before use.

### Immutable booking context (ADR-0380 B2)

The exact consumed catalogue receipt supplies the shared openbank-libs-market BookingContext. Clients supply
only the grant ID; they cannot choose bank, establishment, country or mode. Account columns freeze all four
fields together. Opening and lifecycle events and the account read API retain the same value. Recovery re-reads
the exact receipt after consumption, even after revocation; activation must match the original context. Legacy
null contexts remain unknown and require evidence-backed migration before passport activation.

This PR integrates #16353/#16351 and the exact Catalogue C3 schema prerequisites V19–V21 from #16587, followed by V22.
Deploy context readers before account writers. Branch admission remains restricted to LaunchMode.TEST until
branch launch approval; this change performs no live activation. Rollback stops new writers and retains columns,
receipts and outbox evidence. The shared type is framework-free; SQL immutability remains the owner's rule.

## IBAN generation (#16748)

Generated IBANs take their ISO 7064 check digits from the shared libs-domain `IbanCheckDigits.build`, which also re-validates the result through `Iban`. Output is unchanged; a spec fix in libs-domain now reaches every account opened.

## Jackson mapper boundary

CDI-injected mappers in the account repositories, passport adapter, Kafka publishers and party consumer use Jackson 3 (`tools.jackson.databind.ObjectMapper`), as required by Quarkus 4. Isolated Pact clients retain their explicit Jackson 2 mapper and Kotlin module; payload shapes and event contracts are unchanged.
