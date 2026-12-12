# Architecture

## C4 — System Context

```mermaid
graph LR
  admin[admin-ui]
  acc[account-service]
  intr[interest-service]
  fx[fx-service]
  card[card-issuance-service]

  pc[(product-catalog<br/>:8104)]:::svc
  store[(PostgreSQL<br/>products JSONB + indexed columns)]

  admin -- "GET/POST/PUT /products<br/>GET /fees" --> pc
  acc -. "read product defs" .-> pc
  intr -. "consume pinned rate snapshots" .-> pc
  fx -. "read FX margins" .-> pc
  card -. "read card config" .-> pc

  pc --> store

  classDef svc fill:#dbeafe,stroke:#2563eb
```

The catalog is a **reference-data provider**. It has no downstream calls and no money-path
involvement. Accepted v2 changes create durable outbox records; no broker adapter is enabled yet.
Interest processing must consume a pinned, effective-dated snapshot rather than read the latest
catalog value while accruing money.

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-product-catalog (Quarkus 4.0.1, JDK 25)"
    direction TB
    rest[REST adapters<br/>v1 banking + v2 generic catalog]
    app[Application<br/>legacy CRUD + governed publication]
    dom[Domain<br/>bank Product + framework-free catalog kernel]
    port[Outbound ports<br/>legacy + generic repositories]
    store[Persistence adapter<br/>Reactive Panache + PostgreSQL<br/>Flyway schema]
  end

  rest --> app
  app --> dom
  app --> port
  port --> store
```

## Hexagonal layers (ADR-0002)

The package structure reflects **ports-and-adapters**:

```
com.openbank.productcatalog/
├── domain/                      ◄── core — no framework dependencies
│   └── Product.kt               Product aggregate + value objects:
│                                  Fee, InterestTier, CardConfig,
│                                  MultiCurrencyConfig, OverdraftConfig,
│                                  TermDepositConfig, SavingsConfig,
│                                  TermsAndConditions, ProductVersion
│                                  + enums (ProductType, ProductStatus, …)
│
├── application/                 ◄── use-case orchestration
│   └── ProductCatalogService.kt ProductCatalogService (CRUD + seed +
│                                  fee-schedule flattening),
│                                  ProductRequest (DTO ↔ domain),
│                                  FeeScheduleItem (flattened fee line)
│
└── infrastructure/
    ├── persistence/             ◄── outbound adapter (Reactive Panache/PostgreSQL)
    └── rest/                    ◄── inbound adapters (JAX-RS)
        ├── ProductCatalogResource   /api/v1/products
        └── FeesResource             /api/v1/fees
```

Under Quarkus 4, `CatalogObjectMapperCustomizer` configures the immutable Jackson 3 `JsonMapper.Builder`. Arbitrary-precision numbers and strict duplicate detection remain mandatory before catalog JSON enters the framework-free domain kernel.

`ProductRepository` is the outbound persistence port. Native-image reflection registration lives in infrastructure, keeping the domain free of framework imports (ADR-0002). It also covers the catalog-pack manifest types (`RevisionApprovalPolicy`, `ApprovalRoleSpec`) that `CatalogPackSeeder` deserializes at startup; without them the native image fails to boot.

## Domain model

The aggregate root is **`Product`** (identity `id`/`code`, `name`, `type`, `currency`, lifecycle `status`, pricing `baseRate`/`fee`/`fees[]`). Optional per-type configuration blocks attach rich behaviour:

| Block | Used by | Carries |
|---|---|---|
| `cardConfig` | CURRENT / CREDIT_CARD | networks, tiers, min/max cards, virtual/contactless, monthly fee |
| `multiCurrencyConfig` | multi-currency products | supported currencies, default currency, FX buy/sell margins |
| `overdraftConfig` | CURRENT / OVERDRAFT | arranged/unarranged limits, rates, grace, daily fee |
| `termDepositConfig` | TERM_DEPOSIT | term months, payout frequency, early-withdrawal penalty |
| `savingsConfig` | SAVINGS | tiered interest, withdrawal notice, free withdrawals, bonus rate |

`versionHistory[]` is legacy informational data, not immutable audit evidence. `termsAndConditions[]` carries effective-dated references. ADR-0257 introduces authoritative immutable revisions in v2.

## Fee schedule flattening

`ProductCatalogService.listFeeSchedule()` flattens every product's `fees[]` into a single bank-wide schedule. Each `FeeScheduleItem` carries:

- a stable composite id `"<productId>:<feeId>"`,
- a derived display code `"<PRODUCT_CODE>_<FEE_SLUG>"` (e.g. `CURRENT_PERSONAL_FX_CONVERSION`) that changes with fee metadata,
- the owning product identity (`productId`, `productCode`, `productName`) and its `status`, plus `updatedAt`.

This is what `GET /api/v1/fees` serves, so the admin UI renders pricing without re-fetching each product and never hardcodes a price list.

## Generic v2 aggregate boundary

`ProductSpecification` owns the canonical UUID, immutable code and exact `SchemaRef`.
`ProductOffering` adds market context. `ProductRevision` owns all localized content, schema-governed
attributes, exact decimal prices and effective dates. DRAFT is mutable behind a strong ETag;
PUBLISHED and SUPERSEDED snapshots are database-enforced immutable. Publication requires a checker
different from the stored maker.

## Banking deposit pack v2

`org.openbank.banking.deposit:2` is the declarative deposit profile. It requires a currency,
product type and an `interest` object with an explicit day-count convention and payout frequency.
The rate is either a canonical decimal-string fixed annual rate or a non-empty tier list. The pack
keeps this banking vocabulary outside the industry-neutral kernel and makes the exact profile part
of the immutable published revision.

This is intentionally not a live pricing lookup. A later interest-service adapter must turn a
published profile into an effective-dated rate snapshot before it is used for accrual; querying the
latest catalog document during accrual would make historical interest non-reproducible.

## Events / outbox

Specification, offering, draft, update and publication changes persist the domain row, append-only
audit evidence and a `CatalogChangeEvent` v1 envelope atomically. A failed outbox insert rolls the
whole transaction back. The outbox is intentionally transport-neutral until a delivery adapter ships.

## Pack manifests and revision approval policy (ADR-0345)

Each pack ships `catalog-packs/<pack>/pack.json`. The manifest lists the pack's schemas in registration
order and, per schema version, an optional `approvalPolicy`. A policy has three parts:

- role codes, each bound to an internal authority;
- an optional `requireEffectiveFrom`;
- required top-level attribute values.

The seeder discovers enabled packs from their manifests, so the kernel names no pack, schema, role or
authority. Registered policies are append-only per schema version.

A schema with a policy publishes only when every declared role has approved the exact content digest.
Each role must be approved by a different principal, and never by the maker. Approvals go through
`/api/v2/offerings/{o}/revisions/{r}/approvals/{role}`. `/pension-approvals` is a deprecated alias.
The digest binds the revision number, not the row's optimistic-lock version (#18049). Approvals
given under the earlier lock-version form keep verifying: the lock version each was computed at is
recorded, so a later draft write that leaves the approved content unchanged does not invalidate them,
while a content change does, exactly as for current approvals. Such a draft keeps collecting under
that one digest, and a published revision keeps the digest frozen at publication.

Deployment config binds each authority to the scope and realm role a token must carry together:
`openbank.catalog.approval.authorities.<AUTHORITY>`.

Gate `catalog-kernel-industry-neutral` keeps industry vocabulary out of the kernel. It also pins the
frozen `/api/v1` enum values.

### Passport loan commitment receipts

The lending service can request a one-time passport admission for a signature or disbursement. The
request identifies a durable operation and its exact binding, the published revision ID and immutable content hash, and the FOS or BRANCH route. The catalogue
configures the supported schema at the service-account boundary. Catalogue checks the named service principal, mode, bank, establishment, host country, channel,
customer segment and pack set against the grant. The admission locks the grant row shared with
revocation and uses the same permit ledger as account commitments. A receipt lookup only reads the
exact consumed operation. An earlier signature receipt cannot authorize a new disbursement.

Lending can resolve a proposed route from the catalogue using its exact grant, verified subject
and pinned product revision. The response contains the route's scope and pack-set digest.
It excludes subject evidence details. Resolving the route performs no permit write. The
commitment call rechecks eligibility under the revocation lock.

A refusal for an exact valid commitment command is retained under the grant lock. Retrying the
command returns the same refusal even if eligibility changes later. This lets Lending clear its
local pending state after a definitive refusal while delayed duplicate requests are still arriving.
