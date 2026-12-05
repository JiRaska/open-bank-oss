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
