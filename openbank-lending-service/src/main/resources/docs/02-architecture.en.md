# Architecture

## C4 — context & containers

```
┌──────────────────────────────────────────────────────────────────────┐
│ openbank-lending-service                                               │
│                                                                        │
│  ┌────────────────────┐   ┌───────────────────────┐                   │
│  │ infrastructure/rest │   │ infrastructure/        │                  │
│  │ LendingResource     │   │   servicing            │                  │
│  │ (REST, @RolesAllowed)│  │ InterestAccrualScheduler│                 │
│  └─────────┬───────────┘   └──────────┬────────────┘                   │
│            │ port/in (use cases)       │ AccrueInterestUseCase         │
│            ▼                           ▼                                │
│  ┌────────────────────────────────────────────────────────┐           │
│  │ application/usecase  LendingService                      │           │
│  │  (four-eyes, orchestration; NO credit math — libs owns it)│          │
│  └───┬───────────────┬──────────────────┬──────────────────┘           │
│      │ port/out       │ port/out          │ port/out                    │
│      ▼                ▼                   ▼                              │
│  repositories    LedgerPostingPort    LoanEventEmitter (outbox)         │
│  (Panache)       CollateralValuation  RiskParameterSource               │
│      │                │                   │                             │
│      ▼                ▼                   ▼                              │
│  PostgreSQL      ledger-service       lending_outbox → Kafka            │
│  openbank_lending (POST /journals)    openbank.lending.events           │
└──────────────────────────────────────────────────────────────────────┘
```

## Hexagonal layers (ADR-0002)

| Layer | Package | Responsibility |
|---|---|---|
| **Domain** | `domain.model` | Pure aggregates — `LoanApplication`, `Loan`, `LoanInstallment`, `Collateral`, `ProvisioningSnapshot`, `LoanProvisioningRecord`, `ProvisioningRunOutcome`; status enums; inbound request records. Zero framework imports. |
| **Application** | `application.usecase.LendingService`, `application.port.in`, `application.port.out` | Orchestration + business rules: four-eyes/segregation-of-duties checks, schedule generation, accrual idempotency, write-off, IFRS 9 provisioning delta. Drives the pure `libs.lending` primitives. |
| **Adapters (in)** | `infrastructure.rest.LendingResource`, `infrastructure.servicing.InterestAccrualScheduler`, `infrastructure.servicing.ProvisioningCycleScheduler` | REST surface (role-gated, JWT subject = trusted actor) and the two scheduled servicing/provisioning loops. |
| **Adapters (out)** | `infrastructure.persistence`, `infrastructure.adapter`, `infrastructure.client`, `infrastructure.outbox` | Panache repositories + mappers, ledger posting adapter (REST or no-op), journal factory, outbox dispatcher. |

The domain layer carries **no credit math** — amortization, IFRS 9 ECL and delinquency bucketing are pure primitives in `openbank-libs` (`libs.lending.Amortization`, `Ifrs9`, `Delinquency`), unit-tested independently and reused by the service.

## Key inbound ports (`application.port.in`)

`ApplyForLoanUseCase`, `DisburseLoanUseCase`, `ServicingUseCase`, `AccrueInterestUseCase`, `WriteOffLoanUseCase`, `CollateralUseCase`, `ProvisioningUseCase`, `RunProvisioningCycleUseCase` — all implemented by the single `LendingService`.

## Key outbound ports (`application.port.out`)

| Port | Purpose | Default binding |
|---|---|---|
| `LedgerPostingPort` | Post cash events as double-entry journals | `RestLedgerPostingAdapter` (when `lending.ledger.backend=rest`), else `@Default` no-op |
| `LoanEventEmitter` | Write domain events to the transactional outbox | Panache outbox repository |
| `LoanApplicationRepository` / `LoanRepository` / `InstallmentRepository` / `CollateralRepository` / `ProvisioningRepository` | Persistence | Hibernate Reactive (Panache) |
| `CreditBureauPort` | Creditworthiness signal | conservative no-op (`NoOpLendingAdapters`) |
| `CollateralValuationPort` | Re-value collateral | no-op returns declared value |
| `RiskParameterSource` | IFRS 9 PD/LGD inputs | conservative defaults (PD12m 0.03, PDlifetime 0.20, LGD 0.45) — **not production-calibrated, see 06 — Compliance** |

Outbound ports follow the **platform realization pattern** (ADR-0045): each has an offline-buildable `@Default` no-op so the service builds and boots with zero external dependency; the real integration is a build-time-gated `@Alternative @Priority` adapter.

## Ledger posting — double-entry journals (ADR-0028 D3)

The loan book never mutates balances. Every cash event maps to a balanced two-legged journal via the pure, side-effect-free `LendingJournalFactory`, posted through the same `POST /api/v1/journals` contract `transaction-service` uses. Loans are single-currency, so each entry self-balances within its currency (ADR-0025):

| Posting kind | DEBIT | CREDIT |
|---|---|---|
| `DISBURSEMENT` | Loans Receivable | Funding Clearing |
| `PRINCIPAL_REPAYMENT` | Funding Clearing | Loans Receivable |
| `INTEREST` (cash basis; no longer posted by repayments) | Funding Clearing | Interest Income |
| `INTEREST_ACCRUAL` (due, no cash yet) | Interest Receivable | Interest Income |
| `INTEREST_SETTLEMENT` (cash clears receivable) | Funding Clearing | Interest Receivable |
| `WRITE_OFF` | Loan Loss Expense | Loans Receivable |
| `PROVISIONING`, ECL delta ≥ 0 (impairment increases) | Loan Loss Expense | Loan Loss Allowance |
| `PROVISIONING`, ECL delta < 0 (partial release) | Loan Loss Allowance | Loan Loss Expense |

The journal `idempotencyKey` is the economic-event reference (e.g. `loan:<id>:disbursement`), so replays collapse to a single journal. Interest income is recognized exactly once: the accrual pass books it at due date; cash repayment then *settles* the receivable (`INTEREST_SETTLEMENT`) rather than re-recognizing income. A repayment of interest that is not accrued yet first accrues the whole installment's interest through the same durable intent.

`PROVISIONING` is the one **signed** kind (`LendingJournalFactory.buildProvisioningLines`, mirroring the FX-revaluation delta pattern in `openbank-ledger-service`): the ledger line always carries the delta's absolute value, and its sign only selects which account is debited. It never touches Loans Receivable — provisioning is an impairment overlay, not a change to the recognized asset.

When an independent checker approves or declines an application in `FOUR_EYES`, Lending locks the application and commits the decision and its `credit.application.transition` audit event in one transaction. If the event write fails, the decision rolls back and the checker can retry. Lending signals workflow timers after the commit.

## Outbox → Kafka flow (ADR-0003)

```
LendingService ── writes ──► lending_outbox (same TX as state change)
                                    │
        LendingOutboxDispatcher (@Scheduled every 5s, SKIP overlap, batch 25)
                                    │  Panache.withSession
                                    ▼
                 Kafka topic  openbank.lending.events  (String key = random UUID, String payload)
                                    │
                       mark sent / mark failed (attempt_count, last_error)
```

Emitted event types: `loan.disbursed`, `loan.interest_accrued`, `loan.written_off`, `loan.provisioned`,
and `loan.stage_changed`. The stage-changed JSON body carries `eventType: "loan.stage_changed"` as
well as the outbox's `ce-type` Kafka header, because string-payload consumers route on the body. It
also carries `loanId`, `partyId`, `previousStage`, `newStage`, integer `daysPastDue`, `period`, `asOf`,
`occurredAt`, and source/aggregate metadata. Adding the body discriminator is additive: consumers
that already use it can process the event, while JSON consumers continue to ignore fields they do
not read. The anacredit consumer pact pins the fields its IFRS 9 projection requires.

## Servicing posting loop

`InterestAccrualScheduler` ticks on `lending.servicing.accrual.every` (default `24h`, delayed 30s, `concurrentExecution = SKIP`). Each pass calls `accrueDueInterest(today, batchSize)` (default batch 500), which recognizes interest for every due-but-unaccrued installment, books an `INTEREST_ACCRUAL` journal, flags the row (`interest_accrued`), and emits `loan.interest_accrued`. Zero-interest legs are flagged without a posting.

## IFRS 9 provisioning cycle (ADR-0028 Phase 3)

`ProvisioningCycleScheduler` ticks on `lending.provisioning.cycle.every` (default `24h`, delayed 60s, `concurrentExecution = SKIP`). Each pass derives the current reporting date (`yyyy-MM-dd`) from the injected `Clock` and calls `runProvisioningCycle(period, asOf, batchSize)`. The repository selects nonterminal loans without a row for that date in successive batches until a short batch proves exhaustion. For each selected loan, the cycle:

1. Skips the loan if it already has a `loan_provisioning` row for this `period` (idempotent re-run).
2. Recomputes the IFRS 9 stage/ECL snapshot (the same `Ifrs9.assess` + `Delinquency` primitives `ProvisioningUseCase.assess` uses).
3. Reads the loan's most recent provisioning record (`ProvisioningRepository.findLatestByLoan`), rejects a record newer than `asOf`, and uses zero ECL if none exists.
4. Posts the **delta** (`newEcl − priorEcl`) as a `PROVISIONING` journal — skipped entirely if the delta is zero — and persists the new `loan_provisioning` row either way (the audit trail is written even when nothing is posted).
5. Emits `loan.provisioned` only when a journal was posted.

**PD/LGD are conservative placeholders** (`ConservativeRiskParameterSource`, `RiskParameterSource.DEFAULT_PD_12M/DEFAULT_PD_LIFETIME/DEFAULT_LGD`) until a real risk-parameter adapter is bound (ADR-0028 D4) — see 06 — Compliance for the explicit "not production-calibrated" caveat.

## Resilience

- Ledger calls go through `LedgerCallGuard` with SmallRye Fault Tolerance; REST client timeouts: connect 2s, read 3s.
- OpenTelemetry tracing + Micrometer/Prometheus metrics via libs.

## Product-catalog reads use this service's own identity

The published loan revision read (`ProductCatalogLoanClient`, `GET /api/v2/products/{offeringId}`) is sent with the named OIDC client `m2m`, which authenticates as `openbank-lending` (ROLE_API plus the
`catalog:read` scope), not as the shared `openbank-services` client. product-catalog grants
`catalog.read` to this identity by name (`service-named-catalog-read`); it deliberately refuses the
shared client on ROLE_API alone. If the Keycloak client lacks the `catalog:read` scope, the read is
denied once product-catalog enforces authorization. `M2mOidcClientIdentityWiringTest` pins the
client selection.

### Catalogue distribution on the Czech application route

Before writing a catalogue-backed application, lending reads the current distribution countries
with the effective catalogue revision. A scoped offering must include CZ. Lending assigns CZ
jurisdiction for that route and refuses a contradictory caller-supplied jurisdiction. Historical
offerings with no declared distribution scope follow the existing application path.

For a Czech application with a pinned catalogue revision, Lending first commits the signature
intent, including the revision identity and content hash. The request and the recovery scheduler
use the same operation. Recovery claims due intents across replicas. The application transition,
signature evidence and intent completion commit in one transaction. A later retry must match the
recorded artefact and signer. The intent also records synthetic taint for asynchronous recovery.

### FOS retail installment commitments

On a FOS application the catalogue resolves the grant for the applicant and published product pin.
Lending persists the resolved route in the same transaction as the application. The host
jurisdiction and consumer credit pack are selected from the route and product classification.
Signing and disbursement each stage an immutable operation and use its UUID at the catalogue.
The application row lock and database guard prevent a conflicting transition during a commitment.
A disbursement keeps the loan ID, destination and value date across retries. The scheduler
resumes work and records the cash and exposure events after both cash services confirm.

### Passport lending commitments

The published offering revision supplies the product and its market scope. Catalogue resolves the
approved FOS or BRANCH route for the verified subject. Lending persists the returned mode, host
country, establishment and pack-set digest with the application. Signing and disbursement keep
separate durable intents and consume separate Catalogue permits. The recovery scheduler retries the
original intent after interruption; a refused disbursement cannot post to the ledger or credit the borrower.

BRANCH is exercised in the isolated C3 integration runtime. Normal runtime rejects branch origination
and commitment recovery until B2 provides branch-aware booking. Deploy Catalogue V21 before
upgrading Lending. An older Lending binary should only run where no branch intents were written.

B2 sends the verified branch establishment to Ledger as the book for the disbursement journal.
The journal key, borrower credit key and value date survive recovery. Lending requires the
journal receipt to identify the same book before requesting the borrower credit. Live branch
operation still needs approved branch scope, cash and servicing attribution, and rollout evidence.
