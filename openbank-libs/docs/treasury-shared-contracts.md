# Shared treasury and close contracts

The ADR-0344 branch reuses shared domain types for cross-service values. These are
source contracts, not evidence of rollout, broker delivery, a completed accounting
day or an authorized payment. Deployment holds and required reviews remain in
force.

## Reports and completeness are different values

[`CloseOutcome`](../../openbank-libs-domain/src/main/kotlin/com/openbank/libs/close/CloseOutcome.kt)
contains `RAN`, `SKIPPED` and `REFUSED` for participant reports.
The ledger's completeness read response can additionally show `WAIVED` (an
operator decision, ledger-owned) and `MISSING` (a declared participant with no
report). A missing report is not a report, and only the ledger's operator path may
waive participation. Neither value is a participant outcome, so neither widens the
report request contract.

[`CloseParticipationReporter`](../../openbank-libs-runtime/src/main/kotlin/com/openbank/libs/close/CloseParticipationReporter.kt)
retains the participant-owned sink and delivery behavior. Its metric is
`openbank.close.participation.reports`. Delivery failure is observed without failing the caller's job; the
caller must re-offer persisted outcomes on a later tick. An identical report
already delivered is not sent again while remembered by this process. This is
not a durable exactly-once guarantee. Whether an absent report actually blocks
ledger tie-out depends on the ledger's configured participation mode.

## Custody quantity dimension

[`PortfolioQuantityBasis`](../../openbank-libs-domain/src/main/kotlin/com/openbank/libs/domain/portfolio/PortfolioQuantityBasis.kt)
defines `UNIT`, `FACE_AMOUNT` and `AMORTISED_VALUE`. This dimension describes the
custodian's quantity, independently of the instrument's accounting class.
[`Semt002Reader`](../../openbank-libs-iso20022/src/main/kotlin/com/openbank/libs/iso20022/Semt002Reader.kt)
maps the ISO fields `Unit`, `FaceAmt` and `AmtsdVal` to those respective values;
they must not be treated as interchangeable measurements.

## ISIN validation

[`Isin`](../../openbank-libs-domain/src/main/kotlin/com/openbank/libs/domain/portfolio/Isin.kt)
validates the ISO 6166 wire format, the ISO 3166-1 alpha-2 or ISIN-specific international
prefix, and the Luhn check digit. Treasury's local `Isin` facade delegates to this shared
validator, so portfolio snapshots and security reference records apply the same country-prefix
and checksum rules as other library consumers.

## Producer attribution

[`TopicProducers`](../../openbank-libs-domain/src/main/kotlin/com/openbank/libs/analytics/TopicProducers.kt)
adds `openbank.treasury.payments` → `treasury-service` and
`openbank.swift.institution-transfers` → `swift-service`. This table supplies
producer attribution where an event does not provide its own source. A declared
topic owner alone does not prove that an outbox dispatched or a consumer ran.
swift-service and audit-service consume `openbank.treasury.payments` before its
treasury producer exists, so the topic carries no records until then; the
`event_consumer_liveness` allowlist entry for it (#13698) is removed with the producer.
