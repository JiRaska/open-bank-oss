# Payments outbox gauge absent

`PaymentsOutboxGaugeAbsent` means a payments container is scraped successfully (`up == 1`) but
does not export the outbox gauge its outbox alert reads:

| service label     | gauge                            | blind alert                          |
|-------------------|----------------------------------|--------------------------------------|
| `transaction`     | `openbank_outbox_backlog`        | `TransactionOutboxBacklogStuck`      |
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

1. Query the service's `/q/metrics` (management port) for `openbank_domestic_payments_` or
   `openbank_settlement_`. If the gauge is present under another name or `service` tag, the bean
   and the alert drifted apart: fix whichever side is wrong.
2. If it is not exported at all, check the bean: `DomesticPaymentStrandedGauge` and
   `SettlementStrandedGauge` register in `@PostConstruct` of a `@Startup` bean,
   `SettlementAuditBacklogGauge` in the `init` block of a `@Startup` bean. A removed or renamed
   bean is the usual cause.
3. Meanwhile, query the payment or settlement table for non-terminal rows by status and age.
