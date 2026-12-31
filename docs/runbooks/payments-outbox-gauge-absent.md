# Payments outbox gauge absent

`PaymentsOutboxGaugeAbsent` means a payments container is scraped successfully (`up == 1`) but
does not export the outbox gauge its outbox alert reads:

| service label     | gauge                            | blind alert                          |
|-------------------|----------------------------------|--------------------------------------|
| `transaction`     | `openbank_outbox_backlog`        | `TransactionOutboxBacklogStuck`, `TransactionOutboxNotDispatching` |
| `clearing`        | `openbank_outbox_backlog`        | `ClearingOutboxBacklogStuck`         |
| `swift`           | `openbank_outbox_backlog`        | `SwiftOutboxBacklogStuck`            |
| `domestic`        | `openbank_outbox_backlog`        | `DomesticPaymentOutboxBacklogStuck`  |
| `card-issuance`   | `openbank_outbox_dead_lettered`  | `CardIssuanceOutboxDeadLettered`     |
| `card-processing` | `openbank_outbox_dead_lettered`  | `CardProcessingOutboxDeadLettered`   |
| `sepa-instant`    | `openbank_outbox_dead_lettered`  | `SepaInstantOutboxDeadLettered`      |

Until it is fixed, a stuck outbox or a dead-lettered event in that service does not page.

1. Query the service's `/q/metrics` (management port) for `openbank_outbox_`. If the gauge is
   present under a different `service` tag, the gauge bean's `service` value and the alert drifted
   apart: fix whichever side is wrong.
2. If no outbox gauge is exported at all, check that the service's `*OutboxBacklogGauge` /
   `*OutboxDeadLetterGauge` bean still exists and is `@Startup` with `register()` in
   `@PostConstruct`; a removed or renamed bean is the usual cause.
3. Meanwhile, watch the outbox table directly (rows not `SENT`, and rows in `DEAD`) for that
   service.

## Progress gauges

`PaymentsProgressGaugeAbsent` is the same failure for the saga progress gauges. The alert's
`service` label names the service; `/q/metrics` tells which of its gauges is gone:

| gauge | container | blind alerts |
|-------|-----------|--------------|
| `openbank_domestic_payments_non_terminal_oldest_age_seconds{service="domestic"}` | `domestic-payment` | `DomesticPaymentStrandedBeforeClearing`, `DomesticPaymentStuckInClearing` |
| `openbank_domestic_payments_held_oldest_age_seconds{service="domestic"}` | `domestic-payment` | `DomesticPaymentHeldPastExpiry` |
| `openbank_domestic_payments_redrive_exhausted{service="domestic"}` | `domestic-payment` | `DomesticPaymentRedriveExhausted` |
| `openbank_settlement_non_terminal_oldest_age_seconds{service="settlement"}` | `settlement-service` | `SettlementStrandedMidSaga`, `SettlementStuckAfterCompensation`, `SettlementReversalFailed` |
| `openbank_settlement_non_terminal{service="settlement"}` | `settlement-service` | `SettlementBalanceStateUnknown` |
| `openbank_settlement_audit_unsent_oldest_age_seconds{service="settlement"}` | `settlement-service` | `SettlementAuditUnsent` |
| `openbank_transaction_sagas_stuck` | `transaction-service` | `TransactionSagaStuck` |

1. Query the service's `/q/metrics` (management port) for `openbank_domestic_payments_`,
   `openbank_settlement_` or `openbank_transaction_sagas_stuck`. If the gauge is present under
   another name or `service` tag, the bean and the alert drifted apart: fix whichever side is wrong.
2. If it is not exported at all, check the bean: `DomesticPaymentStrandedGauge` and
   `SettlementStrandedGauge` register in `@PostConstruct` of a `@Startup` bean,
   `SettlementAuditBacklogGauge` in the `init` block of a `@Startup` bean, and `StuckSagaGauge`
   registers `openbank_transaction_sagas_stuck` in `@PostConstruct` of a `@Startup` bean with a
   strong reference. A removed or renamed bean is the usual cause.
3. Meanwhile, query the payment, settlement or transaction table for non-terminal rows by status
   and age.

## Billing and lending

Same failure outside the payments namespace:

| alert | gauge | container (namespace) | blind alerts |
|-------|-------|-----------------------|--------------|
| `BillingOutboxGaugeAbsent` | `openbank_outbox_dead_lettered{service="billing"}` | `billing-service` (`billing`) | `BillingOutboxDeadLettered`, `BillingOutboxDeadLetteredNew` |
| `LendingGaugeAbsent` | `openbank_outbox_backlog{service="lending"}` | `lending-service` (`lending`) | `LendingOutboxBacklogStuck` |
| `LendingGaugeAbsent` | `openbank_lending_provisioning_unresolved_prior_days{service="lending"}` | `lending-service` (`lending`) | `LendingProvisioningPriorDayUnresolved` |
| `LendingGaugeAbsent` | `openbank_lending_repayment_pending_oldest_age_seconds{service="lending"}` | `lending-service` (`lending`) | `LendingRepaymentPendingTooLong` |
| `LendingGaugeAbsent` | `openbank_lending_exit_open_oldest_age_seconds{service="lending"}` | `lending-service` (`lending`) | `LendingExitOpenTooLong` |

Query `/q/metrics` for the gauge. Beans: `BillingOutboxDeadLetterGauge` and
`LendingOutboxBacklogGauge` register in `@PostConstruct` of a `@Startup` bean;
`ProvisioningCycleScheduler` registers its gauges in a `StartupEvent` observer;
`LoanRepaymentRecoveryScheduler` registers them when its `@Startup` bean is constructed. Meanwhile,
watch the billing outbox `DEAD` rows, the lending outbox backlog, the provisioning run for the prior
day, and the `PENDING` rows of `loan_repayment` directly.
