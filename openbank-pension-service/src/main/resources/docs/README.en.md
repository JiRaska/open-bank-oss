# openbank-pension-service — Documentation

> **What it is:** the participant side of the pension platform: the `PensionContract` lifecycle, strategy elections, contribution schedule, beneficiaries, and evaluation of effective-dated jurisdiction packs ([ADR 0334](../../../../docs/adr/0334-pension-fund-platform.md)). **What it is NOT (slice S1):** a unit register or a payment engine. It collects no contribution and pays nothing out yet.

This documentation is published by the service at the management endpoint `/q/openbank/docs` (Docs-as-Service, [ADR 0019](../../../../docs/adr/0019-docs-as-service.md)).

## TL;DR

- **Tech stack:** Kotlin / Quarkus 3.x / Hibernate Reactive Panache / PostgreSQL (`pension-db`, CNPG)
- **Ports:** 8171 (app), 8090 (management)
- **Events:** none yet.
- **Auth:** `ROLE_API`, `ROLE_OPERATOR` or `ROLE_ADMIN`. A caller without a staff role must send `X-Customer-Party-Id` and only sees that participant's contracts; another party's contract answers 404. Staff read only.
- **Idempotency:** `Idempotency-Key` is required on every POST.
- **Jurisdiction packs:** `jurisdiction-packs/*.json`, loaded and validated at startup. A contract pins the pack version in force on its creation date. The CZ/DPS and CZ/DIP packs are reference data pending legal review.

## API

| Method & path | What it does |
|---|---|
| `GET /api/v2/pension/contracts/{id}` | Read a contract with its strategy history |
| `GET /api/v2/pension/transfers` | The participant's own transfers, in and out (pending by default) |
| `POST /api/v2/pension/transfers/{id}/withdrawal` | Withdraw a transfer-out (or the consent to one) before it is valued — SCA-signed |
| `PUT /api/v2/pension/contracts/{id}/strategy` | Elect or change the strategy (history kept) |
| `POST /api/v2/pension/contracts/{id}/suspend` / `resume` | Pause / resume contributions |
| `POST /api/v2/pension/contracts/{id}/incentive-evaluation` | Incentives of the pinned pack for one contribution |
| `GET /api/v2/pension/contracts` | The participant's own contracts (staff: by status, optional free-text `q`) |
| `POST /api/v2/pension/simulations` | Illustrative projection per strategy (not advice) |
| `PUT /api/v2/pension/contracts/{contractId}/exit/payouts/{payoutId}/account` | SCA-bound, held (3 days), notified payout-account change |
| `GET /api/v2/pension/operator/payouts`, `GET /api/v2/pension/death-claims` | Staff queues |
| `GET /api/v2/pension/reporting/participant-aggregates` | Period aggregates for the ČNB returns: counts and sums only, staff-reported (#12425) |

Activation happens only through the onboarding workflow (signed application, cooling-off, first
contribution or transfer-in); termination is the S5 quote/sign flow under `/exit`. Every POST
requires `Idempotency-Key` and a retry is answered from the first response.

## Payout sweep heartbeat

The payout recovery sweep registers workflow `pension-payout-schedule-sweep` at startup. Its expected interval comes from `openbank.pension.payout-sweep.every` (default `1h`), the same setting used by the scheduler. A completed sweep records a heartbeat even when there are no overdue installments. A failed repository read or failed workflow restart does not record success.

`openbank_workflow_success_recorded` distinguishes a registered workflow that has not completed from a successful run. `openbank_workflow_last_success_age_seconds` is seeded at registration, so its startup value alone is not proof that a sweep ran. The existing overdue-installment gauge measures workload; the heartbeat measures execution.

An `off` or `disabled` interval disables the schedule and publishes no workflow heartbeat.

## Staff contract search

Staff (`ROLE_OPERATOR`/`ROLE_ADMIN`) can pass a free-text `q` on
`GET /api/v2/pension/contracts`. It matches, case-insensitively, a fragment of the contract
id or participant party id, the product line, the participant birth date — both the ISO
form (`1985-05-05`) and the digit-only form (`850505`) — and the payment reference
(variabilní symbol) via `pension_contract_references`. The response carries
`participantBirthDate` so same-named participants can be told apart. A participant caller
without a staff role cannot use `q`; the parameter is ignored and only that party's own
contracts are returned.

`GET /api/v2/state-contributions/deadlines` returns the filing-deadline view of the state
contribution return for a reference date. The resource calls a no-argument service method;
resolving "today" inside the service (a default argument read on the CDI client proxy)
NPE'd, so the method resolves the clock on the real bean and only the scheduler passes an
explicit date.

### Multi-currency return reports

The monthly state-contribution return report (ZDPS §18(4), `POST .../state-contribution/return-reports`)
is filed **once per currency**. Every DUE return is grouped by its ISO 4217 currency and each group
goes out as its own report and file (`VR-<month>-<currency>-<id>.txt`). Amounts of different
currencies are never added together or converted: the report header names its currency
(`H;cz-mf-state-contribution-v1;RETURNS;<IČO>;<YYYY-MM>;<currency>;<count>;<total>`) and totals only
its own lines, computed with the libs `Money` type, which refuses a cross-currency sum. A return in
EUR therefore never blocks the CZK report. The response lists them in `reports` (`report` is the
first, kept for older clients); each carries `currency` and `total`, persisted on
`pension_return_reports` (`V16__return_report_currency`). A return whose currency is not a valid
ISO 4217 code is refused when it is created. The `openbank_pension_state_contribution_return_amount_total`
metric is labelled per currency; any value that is not ISO 4217 is recorded as `currency="INVALID"`,
so the label set stays bounded.

## Contribution allocation provenance

Before the first order for a credited contribution reaches pension-fund-service, the service records
the whole allocation decision in the fund order plan (`V17__fund_contribution_allocation_snapshot`):
the contribution identity (id, payment id, source, employer, value date, receipt time), the provider,
the jurisdiction-pack version, the decision date (the value date, or the first election's effective
date for a payment that predates the contract), the strategy elected on that date
with its register id, version and target weights, and one order key per leg. A retry replays that
plan and never re-reads the strategy, so a strategy that takes effect between attempts or a NAV
change cannot alter the legs. For a plan with `KNOWN` provenance, the same payment key arriving with
a different contribution is refused. Plans saved before this change carry provenance `UNKNOWN`, are
matched by payment key and request only, and replay with their original order keys; nothing is
backfilled. The target weights and version are the register's values at
first placement, not a historical lookup.

## Participant reporting for the ČNB returns

`GET /api/v2/pension/reporting/participant-aggregates` serves one period's aggregates for the
ČNB returns (#12425, ADR-0336 D4). It returns counts and sums only — no contract, party or
participant attribute. It counts contracts in force at period end by product line, age band and
status, and totals contributions (by source, including state contributions) and payouts. It is a
staff reporting read; it does not mutate contracts and is not a participant self-service endpoint.

Payout totals are measured by the persisted SETTLED transition time: the settlement record stores
the `settledAt` event time received from domestic-payment (migration `V15__payout_settlement_time`).
During a rolling deployment, older SETTLED events without `settledAt` remain in the consumer's DLQ
and are not silently re-dated.

### Additive internal TLS rollout

The GitOps deployment exposes TLS 1.3 on port 8443 alongside the existing HTTP
listener. A cert-manager Certificate supplies the server identity from the internal
CA; the directory-mounted PEM certificate and key reload every hour.

Deploy the Certificate and server listener first. Before switching a caller to
HTTPS, verify Certificate readiness, the service DNS SAN, a trusted TLS handshake,
and caller network-policy access to 8443. Keep HTTP during mixed-version operation;
removing it requires a separate caller inventory and rollout. If the new listener
fails, retain the existing caller URL and revert the additive server configuration.
The production 8443 listener requires a trusted client certificate; API requests also
require an independently authenticated bearer token. Tax-reporting uses its own
client certificate and the private-CA trust store. `ListenerAuthParityIT` verifies
certificate enforcement and bearer authentication on both listeners locally; it
does not prove deployed certificate readiness or caller compatibility.

`ServerTlsIT` proves PEM loading, TLS 1.3 negotiation, rejection of an untrusted
certificate, and continued HTTP service with ephemeral test keys. Deployment
declarations and this test do not prove that a cluster Certificate is ready.

## Catalog revision approvals

The strategy-instrument catalog adapter reads generic revision approvals and the
`approvalDigest` from product-catalog. The older `pension-approvals` alias remains
served by the catalog during the transition, but this service no longer calls it.
Roll out the updated pension client before retiring the alias in a later catalog
change; the catalog must keep both routes available until then.

## Published DIP catalog regression

Run `./gradlew :openbank-pension-service:dipCrossServiceIT` from the repository root.
The task supplies `openbank.test.dip.fixture` from the product-catalog seed at
`openbank-product-catalog/src/main/resources/catalog-seeds/retirement/cz-illustrative-offerings.json`.
This synthetic fixture test does not verify a live catalog, publication or deployment.

## Repeatable synthetic demonstration

Run `python3 openbank-pension-service/demo/pension_demo.py run` from the repository root.
The runbook at `openbank-pension-service/demo/README.md` describes the presenter sequence,
reset and evidence. The runner creates separate disposable Alpha/Beta pension-service test
contexts, then verifies the fund service independently, and writes an HTML/JSON report under
`build/pension-demo/`. Failed, skipped or stale test results cannot produce a passed report.

The Gradle property `-PpensionDemoCompany=alpha|beta` selects only test fixtures; ordinary test
and runtime defaults remain unchanged. This demonstration needs no real provider identity or
production ownership approval. It uses synthetic data and simulated external collaborators.
It does not prove simultaneous deployment isolation with real OIDC/OPA tokens, real settlement
or a fully connected production money path. Those capabilities remain in #12472 and #12479.

## Contract testing (consumer pacts)

The consumer pact test `PensionFundPactConsumerTest` compiles in the isolated
`consumerPactTest` source set, which by design compiles only `**/*PactConsumerTest.kt`
plus helpers each service explicitly includes (CI isolation, see the
`openbank.quarkus-service` convention). Its in-memory fund-order plan backend
(`InMemoryFundOrderPlans`) therefore must stay listed in the
`consumerPactTest` include in `build.gradle.kts`; without it,
`compileConsumerPactTestKotlin` fails with an unresolved reference.

## Operational metrics

The management metrics endpoint exposes pension transition and outcome counters, including
SCA consumption, funding, state contributions and payout-account changes. Counters describe
observed application outcomes; they are not evidence of settlement on an external rail.
State gauges report contract and aggregate statuses, queue sizes and the oldest queued age.
The `pension-state-gauges` job refreshes them every 60 seconds by default
(`openbank.pension.state-gauges.every`). A new pod publishes no state series until its first
successful snapshot. A failed refresh leaves the previous values in place; check workflow
liveness before treating those values as current. Labels use bounded categories, never party
or contract identifiers.

## Annuity partner wire format

Requests to the reference annuity partner omit absent optional properties and
null-valued map entries; they do not send JSON null as an alternative value.
Partner responses may add fields without breaking parsing; decimal amounts
and date handling retain the protocol contract. The protocol contract tests
validate outgoing requests and parse the documented offer examples.

## Workflow activities and calls to other services

Exit, onboarding and transfer activities run on Temporal threads and read and write the database on a Vert.x context. After a call that completes on another thread, such as the annuity partner's HTTP answer, the activity returns to that context before it continues, so the write that records the answer is made in the same attempt (#18759). An annuity purchase that stays `SELECTED` after the partner accepted the application, or a transfer-out without a redemption reference after the fund accepted the order, is therefore a fault and not an expected wait.

A transfer-out stores `paymentIntentAt` on the transfer before it pays the receiving provider (#19361). The payment is keyed by the transfer id, so a retry pays once. A failure after that claim, including a failed write of `SETTLED`, is `TransferPaymentUnresolvedException` and the workflow retries settlement. The counterparty stub raises `IntegrationUnavailableException` before any request leaves this process. That refusal clears `paymentIntentAt` only when this settlement attempt created the claim, and compensation may then reverse the redemption. If the claim was already stored, the same refusal keeps it. Any other payment failure keeps the claim. Compensation stores `compensationIntentAt` on the same versioned row before it reverses the redemption, and it reverses only when `paymentIntentAt` is absent and the status is still compensable. Settlement pays only a `VALUATED` transfer whose compensation reservation is absent. A compensate that read the row before the claim loses the version check and does not reverse. A late settle after compensation does not pay. A transfer that never reached the claim is still compensated. Rows written before these fields read them as absent.

The partner application carries the key `pension-annuity-<payoutId>-apply`, the same on every attempt. The service relies on the partner to return the existing application for a repeated key, as the reference protocol requires. If the premium payment is cancelled before its outcome is known, the application is kept and the next attempt repeats the payment with its original key. Only a refusal that provably came before any payment cancels the application at the partner.

### Annuity premium: what each stored state means

The premium instruction (key `pension-annuity-<payoutId>-premium`) decides whether the premium is paid or refused (#19354). An attempt that finds no instruction checks that the partner is still active under the quoted terms and that the payment service can ever take the order (its currency and account), and then writes the result: `PENDING` (pay) or `REFUSED` (never pay). The key is unique, so of two overlapping attempts only one writes; the other reads that row and follows it.

| Instruction | Who writes it | Meaning | Next attempt |
|---|---|---|---|
| none | | No attempt has decided. While a payout account setting is missing, or its `account-id` is not a UUID, every attempt ends here | Decides as above |
| `REFUSED`, with `refusal_reason` | The attempt that refuses, before it calls the partner | Final. The premium is never sent under this key | Finishes the cancellation at the partner and returns the money as the pack says |
| `PENDING`, no payment reference | The attempt that will pay, before it calls the payment service | An attempt may have paid | Repeats the payment with the same key, even if the partner has since been disabled or changed. domestic-payment returns the payment it already has; if it has none, it makes the payment now, to the approved terms stored with the application. If the configured payout account has changed since the first call, domestic-payment refuses the repeated key as a conflict (409); the purchase then waits for an operator |
| `SENT` | The attempt that paid, from `PENDING` | The premium was handed to the payment service | Uses the reference; no payment is sent |
| `SETTLED`, `REJECTED` | The settlement events of domestic-payment, matched by payment reference | Outcome of the payment | Uses the reference; no payment is sent |

Nothing turns `PENDING` into `REFUSED` or back: an attempt that has read `PENDING` may be calling the payment service at that moment.

A failure after the payment, for example a failed write of the reference, is reported as `AnnuityPaymentUnresolvedException`. A partner that answers with an error while the application is cancelled after a refusal is reported as `AnnuityStepPendingException`; one that cannot be reached surfaces as the I/O exception itself. A partner HTTP 5xx is `PartnerUnavailableException`. A missing payout account setting (`openbank.pension.payments.payout.*`) is reported as `PaymentRailNotConfiguredException`, and an error in the log names the settings without their values; it refuses and cancels nothing. The workflow retries all of these. `AnnuityPaymentUnresolvedException` also covers a client refund of an annuity, and answers 409 when an operator's sync meets it.

The workflow makes at most 10 attempts and then ends as failed. An operator restarts a purchase that is still `SELECTED` or `APPLIED` with `POST /api/v2/pension/operator/annuity-purchases/{purchaseId}/sync` (#19368). Sync places the purchase only while the payout is `IN_PAYMENT`, with the same keys, so it cannot pay twice. It restarts the payout workflow only when that payout is `CONFIRMED` or `IN_PAYMENT`: a `QUOTED` payout has not been confirmed, and starting it would remit withholding first. A purchase that stays `APPLIED` for more than 2 hours raises `PensionAnnuityPurchaseAppliedStuck`. Until then an operator can:

- no instruction: correct what the log names, for example the payout account settings, and have the confirmation repeated.
- `REFUSED`: remove the cause, for example restore the connection to the partner, and have the confirmation repeated. The rest is completed automatically.
- `PENDING`: look up the instruction key in domestic-payment first, and do not return the money by hand, because the premium may have been paid. After a 409 restore the payout account configuration the first call used, then have the confirmation repeated.

Before this version is deployed, and again after the rollout, list the purchases an earlier version cancelled, or may have cancelled, although it had recorded an instruction. The query only reads:

```sql
SELECT p.aggregate_id, p.status, p.body::jsonb ->> 'compensation' AS compensation,
       i.status AS instruction, i.payment_ref, p.updated_at
  FROM pension_annuity_purchases p
  JOIN pension_payment_instructions i
    ON i.idempotency_key = 'pension-annuity-' || p.aggregate_id || '-premium'
 WHERE (p.status = 'FAILED' AND p.body::jsonb ->> 'failureReason' LIKE 'premium not sent%'
        AND i.status IN ('PENDING', 'SENT', 'SETTLED'))
    OR (p.status = 'APPLIED' AND i.status = 'PENDING')
 ORDER BY p.updated_at;
```

`SENT` or `SETTLED` means the premium left. With `PENDING`, look up the key in domestic-payment: the earlier version left that status after a true refusal too. Resolve each row whose `compensation` is `NONE` and whose premium left before its confirmation is repeated, because any version returns the money of a `FAILED` purchase. Where `compensation` has another value, the money was returned as well. For an `APPLIED` row also ask the partner whether the application still stands: an earlier version may have cancelled it there without saving that, and the next attempt would pay for it.

During the rollout and after a rollback, an earlier version still treats a failure after the payment as a refusal. It also checks the partner before it reads any instruction, so if a partner is disabled after a new pod has paid, an old pod can cancel and compensate. Disable no partner during the rollout, or stop the old pods completely first. An earlier version does follow a stored `REFUSED`: it cannot read that status and takes this as a refusal by the payment service, so it does not pay. Keep the V18 schema when rolling back.

## Build-time wiring

- **OPA policy decision point.** `openbank.authz.opa-pdp-producer.enabled: true` makes libs-runtime's `OpaPolicyDecisionPointProducer` supply the OPA sidecar client, configured by `opa.url`, `opa.path` and `opa.timeout-ms` (default 500 ms). It is read at build time.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Local dev messaging

The `%dev` profile has no messaging override. `smallrye-in-memory` is a test-only dependency, so in dev the channels keep the `smallrye-kafka` connector and Quarkus Kafka Dev Services starts the broker. Only the `%test` profile uses the in-memory connector (#13175).

## Pension-fund API v2 client transition

The fund client now calls pension-fund-service `/api/v2` for holdings, orders, priced transactions and strategy reads. Its client-credentials identity, TLS bucket and idempotency-key forwarding are unchanged. This is an outbound contract migration; this service's public `/api/v2/pension` contract is unchanged. Consumer Pact and mutual-TLS fixtures use the new provider paths.

Before a separately approved client rollout, verify every active fund backend serves v2. The provider retains deprecated v1 aliases for these unchanged operations, so older client images can coexist; that is not proof the target environment already runs the new provider. Roll back callers before selecting a v1-only provider. No deployment or live order execution is authorized by the source migration.

## Mutation testing

The build applies the pitest plugin to the domain package of this money-path service. It runs only from the weekly and manual `pitest.yml` workflow, as an advisory score (ADR-0063), and is not part of `check` or any per-PR gate. Runtime behaviour, the API and the resolved runtime classpath are unchanged.

PIT's `*` package glob does not cross package boundaries. `targetTests` therefore lists the domain,
application and feature-oriented unit suites explicitly, including onboarding, maintenance, state
contribution, funding, valuation and reporting. Those tests specify domain behaviour even where their
package follows the feature rather than the mutated class. Quarkus, Pact, migration and infrastructure
suites remain outside PIT and continue to run in the ordinary test gate. Run the local measurement with
`./gradlew :openbank-pension-service:pitest`; the report is written to
`openbank-pension-service/build/reports/pitest/`.

## Party erasure inventory (preparation only)

The PostgreSQL tests use in-memory messages. Production has no erasure subscription or outcome publisher.
The inventory only counts direct party links, participant contracts and their records, payments assigned to those
contracts, and employer enrolments and contributions. A row linked through both roles counts once. An employer link
alone does not include an employee's contract. All counts await a retention decision (#15755). Confirm the applicable
product rules, record class, retention period and start under ADR-0334 before activation.

A zero count covers only those links. Separate review is needed for beneficiaries and claimants in other people's
contracts, unassigned payments, filing batches, stored API responses and personal data embedded in payloads.
