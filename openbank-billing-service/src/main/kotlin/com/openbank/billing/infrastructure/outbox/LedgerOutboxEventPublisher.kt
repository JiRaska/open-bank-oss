// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.outbox

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.billing.application.port.out.BillingAssessmentRepository
import com.openbank.billing.application.port.out.BillingPocketPostingReceipt
import com.openbank.billing.application.port.out.FeeRebillPort
import com.openbank.billing.application.port.out.LedgerPostingPort
import com.openbank.billing.domain.FeeJournalCommand
import com.openbank.billing.domain.FeeLedgerProtocol
import com.openbank.billing.domain.FeeReversalCommand
import com.openbank.billing.infrastructure.client.BillingJournalFactory
import com.openbank.billing.infrastructure.scheduler.BillingCloseJobs
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.MutinyEmitter
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import org.apache.kafka.common.header.internals.RecordHeaders
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Message
import java.util.UUID

/**
 * The billing outbox's [OutboxEventPublisher]: unlike Kafka-publishing services (interest,
 * standing-order), billing's outbox row IS the intent to post a ledger journal, so "publishing"
 * an entry means calling the ledger directly via [LedgerPostingPort] — not emitting an event
 * (ADR-0143 step 2: "the posting is dispatched through the service's own transactional outbox").
 * On success, the assessed fee is marked POSTED with the returned journal id so the DST
 * conservation invariant (phase 2d) and operator queries can see the outcome without joining
 * back to the ledger.
 *
 * Dispatches on [OutboxEntry.eventType] (ADR-0143 phase 2e): a `billing.fee.reversal-intent.v1`
 * row posts the COMPENSATING journal via [LedgerPostingPort.postReversal] and marks the fee
 * REVERSED, instead of the charge path's `post`/`markPosted`.
 *
 * A third eventType, `billing.annual-fee-summary.ready` (ADR-0248), is neither a charge nor a
 * reversal — it is relayed to Kafka via [emitter] instead of called against the ledger, since
 * document-service (not ledger-service) is the consumer. This is billing-service's FIRST Kafka
 * publisher: every prior outbox row here was "publish" meaning "POST to ledger-service" (this
 * file's own class KDoc above says so explicitly), so [emitter] and the
 * `openbank.billing.annual-fee-summary.scheduler` Kafka channel in `application.yaml` are new,
 * not a reuse of an existing billing Kafka topic — there wasn't one before this ADR.
 */
@ApplicationScoped
class LedgerOutboxEventPublisher @Inject constructor(
    private val ledger: LedgerPostingPort,
    private val assessments: BillingAssessmentRepository,
    @Channel("billing-events-out") private val emitter: MutinyEmitter<String>,
    private val meters: MeterRegistry,
    private val rebills: FeeRebillPort,
    private val recordOnly: BillingRecordOnlyOutbox? = null,
) : OutboxEventPublisher {

    /**
     * Test construction without a re-bill store. FAIL-CLOSED: every re-bill row is refused, so a test
     * (or anything else) built this way can never settle a fee through `rebillOf`.
     */
    constructor(
        ledger: LedgerPostingPort,
        assessments: BillingAssessmentRepository,
        emitter: MutinyEmitter<String>,
        meters: MeterRegistry,
    ) : this(ledger, assessments, emitter, meters, FeeRebillPort { _, _ -> false })

    private val mapper = jacksonObjectMapper().findAndRegisterModules()

    override suspend fun publish(entry: OutboxEntry) {
        when (entry.eventType) {
            BillingRecordOnlyOutbox.EVENT_TYPE -> checkNotNull(recordOnly).record(entry)
            REVERSAL_INTENT_EVENT_TYPE -> publishReversal(entry)
            ANNUAL_FEE_SUMMARY_EVENT_TYPE -> publishAnnualFeeSummary(entry)
            else -> publishCharge(entry)
        }
    }

    private suspend fun publishCharge(entry: OutboxEntry) {
        val payload = mapper.readValue(entry.payload, FeePostIntentPayload::class.java)
        val command = FeeJournalCommand(
            idempotencyKey = payload.idempotencyKey,
            cycleId = payload.cycleId,
            accountId = payload.accountId,
            feeId = payload.feeId,
            amount = payload.amount,
            currency = payload.currency,
            description = payload.description,
            accountingClass = accountingClassOf(payload.accountingClass, payload.idempotencyKey),
            ledgerProtocol = payload.ledgerProtocol ?: FeeLedgerProtocol.LEGACY,
        )
        // A re-bill (runbook 0033) posts under its OWN new key but settles the ORIGINAL fee row - but
        // only when that pairing was approved and recorded. An outbox row is just text: a hand-written
        // one naming any `rebillOf` would otherwise mark an arbitrary fee POSTED with this journal.
        // Refused BEFORE posting, so nothing reaches the ledger; the throw leaves the row retrying to
        // DEAD, where the dead-letter alert and runbook 0026 pick it up.
        val rebillOf = payload.rebillOf
        if (rebillOf != null && !rebills.isAuthorised(payload.idempotencyKey, rebillOf)) {
            meters.counter("openbank.billing.fee.rebill.refused").increment()
            log.warnf(
                "re-bill row %s names %s without an approved billing_fee_rebill record - refused",
                payload.idempotencyKey,
                rebillOf,
            )
            throw UnauthorisedRebillException(payload.idempotencyKey)
        }
        val feeKey = rebillOf ?: payload.idempotencyKey
        val journalId = try {
            SyntheticTaintKafkaRail.withTaint(entry.synthetic) { ledger.post(command) }
        } catch (e: WebApplicationException) {
            if (!BillingCloseJobs.isClosedDayRejection(e)) throw e
            refuseClosedDay(feeKey)
            return
        }
        if (command.ledgerProtocol == FeeLedgerProtocol.TYPED) {
            assessments.savePocketPostingReceipt(
                BillingPocketPostingReceipt(
                    feeIdempotencyKey = feeKey,
                    ledgerTransactionId = BillingJournalFactory.transactionId(command.idempotencyKey),
                    journalId = journalId,
                    reversal = false,
                    synthetic = entry.synthetic,
                ),
            )
        } else {
            assessments.markPosted(feeKey, journalId)
        }
    }

    /**
     * The ledger refused the charge because its accounting day no longer accepts postings (ADR-0342
     * D4, `409 ACCOUNTING_DAY_CLOSED`). Retrying cannot succeed — the day stays closed — so the fee is
     * marked FAILED now instead of after the outbox exhausts its retries, and the row completes. The
     * refusal is a close outcome, not lost: `BillingCloseParticipationScheduler` counts the cycle's
     * FAILED fees and reports the day REFUSED, which holds the ledger's close until an operator waives
     * it. Logged with the idempotency key only, never the account.
     */
    private suspend fun refuseClosedDay(idempotencyKey: String) {
        assessments.markFailed(idempotencyKey)
        meters.counter("openbank.billing.fee.post.closed_day_refusals").increment()
        log.warnf("fee posting %s refused by the ledger: ACCOUNTING_DAY_CLOSED - marked FAILED", idempotencyKey)
    }

    private suspend fun publishReversal(entry: OutboxEntry) {
        val payload = mapper.readValue(entry.payload, FeeReversalIntentPayload::class.java)
        val command = FeeReversalCommand(
            idempotencyKey = payload.idempotencyKey,
            originalIdempotencyKey = payload.originalIdempotencyKey,
            cycleId = payload.cycleId,
            accountId = payload.accountId,
            feeId = payload.feeId,
            amount = payload.amount,
            currency = payload.currency,
            reason = payload.reason,
            accountingClass = accountingClassOf(payload.accountingClass, payload.idempotencyKey),
            ledgerProtocol = payload.ledgerProtocol ?: FeeLedgerProtocol.LEGACY,
            originalJournalId = payload.originalJournalId,
        )
        val reversalJournalId = SyntheticTaintKafkaRail.withTaint(entry.synthetic) { ledger.postReversal(command) }
        if (command.ledgerProtocol == FeeLedgerProtocol.TYPED) {
            assessments.savePocketPostingReceipt(
                BillingPocketPostingReceipt(
                    feeIdempotencyKey = command.originalIdempotencyKey,
                    ledgerTransactionId = BillingJournalFactory.transactionId(command.idempotencyKey),
                    journalId = reversalJournalId,
                    reversal = true,
                    synthetic = entry.synthetic,
                ),
            )
        } else {
            assessments.markReversed(payload.originalIdempotencyKey, reversalJournalId)
        }
    }

    /**
     * Relays the annual-summary row to Kafka as-is (the payload is already the final wire JSON —
     * built by `AnnualFeeSummaryOutboxPayloads` in `BillingAssessmentRepositoryImpl` when the row
     * was appended, ADR-0248). Same addressing convention as every Kafka-publishing outbox in the
     * fleet (`KafkaInterestOutboxEventPublisher`, `KafkaStandingOrderOutboxEventPublisher`):
     * partition key = aggregate id, `ce-id`/`idempotency-key`/`ce-type` headers via
     * [OutboxKafkaHeaders], so an at-least-once consumer can dedupe and downstream ordering is
     * preserved per (accountId, year) aggregate.
     */
    private suspend fun publishAnnualFeeSummary(entry: OutboxEntry) {
        val kafkaHeaders = RecordHeaders()
        OutboxKafkaHeaders.headersFor(entry).forEach { (k, v) -> kafkaHeaders.add(k, v.toByteArray()) }
        val metadata = OutgoingKafkaRecordMetadata.builder<String>()
            .withKey(OutboxKafkaHeaders.partitionKey(entry))
            .withHeaders(kafkaHeaders)
            .build()
        emitter.sendMessage(Message.of(entry.payload).addMetadata(metadata)).awaitSuspending()
    }

    /**
     * A row written before ADR-0341 carries no class. It is still posted -- refusing would strand a
     * charge the customer's statement already shows -- as the demand-deposit class. In CZK
     * (CUSTOMER_DEPOSIT_DEMAND, PRINCIPAL, CZK) resolves to 2100, exactly the account those rows were
     * written for (`FeeJournalsUnchangedTest` pins it). Such a row in another currency resolves to that
     * currency's control account (2101-2103) rather than the CZK 2100 the ledger always refused it on.
     * The fallback is COUNTED so its disappearance is observable. Rows written by this release always
     * carry the class.
     */
    private fun accountingClassOf(fromPayload: String?, idempotencyKey: String): String {
        if (fromPayload != null) return fromPayload
        meters.counter("openbank.billing.fee.post.legacy_payload").increment()
        log.warnf("outbox row %s predates accounting classes; posting as %s", idempotencyKey, LEGACY_FALLBACK_CLASS)
        return LEGACY_FALLBACK_CLASS
    }

    private val log = org.jboss.logging.Logger.getLogger(LedgerOutboxEventPublisher::class.java)

    private companion object {
        const val LEGACY_FALLBACK_CLASS = "CUSTOMER_DEPOSIT_DEMAND"
        const val REVERSAL_INTENT_EVENT_TYPE = "billing.fee.reversal-intent.v1"

        /** Mirrors `BillingAssessmentRepositoryImpl.ANNUAL_FEE_SUMMARY_EVENT_TYPE` (ADR-0248). */
        const val ANNUAL_FEE_SUMMARY_EVENT_TYPE = "billing.annual-fee-summary.ready"
    }
}

/** A re-bill outbox row with no approved `billing_fee_rebill` record behind it (runbook 0033). */
class UnauthorisedRebillException(rebillKey: String) :
    IllegalStateException("re-bill $rebillKey has no approved billing_fee_rebill record")

/** The `billing.fee.post-intent.v1` outbox payload shape (written by `BillingAssessmentRepositoryImpl`). */
private data class FeePostIntentPayload(
    val schemaVersion: Int,
    val idempotencyKey: String,
    val cycleId: String,
    val accountId: String,
    val feeId: String,
    val amount: java.math.BigDecimal,
    val currency: String,
    val description: String,
    val accountingClass: String? = null,
    val productRevisionId: String? = null,
    /**
     * Set only on a re-bill row (runbook 0033, `billing_fee_rebill`): the idempotency key of the fee
     * the ledger refused into a closed day. [idempotencyKey] is then the new, recorded key.
     */
    val rebillOf: String? = null,
    val ledgerProtocol: FeeLedgerProtocol? = null,
)

/** The `billing.fee.reversal-intent.v1` outbox payload shape (written by `BillingAssessmentRepositoryImpl`). */
private data class FeeReversalIntentPayload(
    val schemaVersion: Int,
    val idempotencyKey: String,
    val originalIdempotencyKey: String,
    val cycleId: String,
    val accountId: String,
    val feeId: String,
    val amount: java.math.BigDecimal,
    val currency: String,
    val reason: String,
    val accountingClass: String? = null,
    val ledgerProtocol: FeeLedgerProtocol? = null,
    val originalJournalId: UUID? = null,
)
