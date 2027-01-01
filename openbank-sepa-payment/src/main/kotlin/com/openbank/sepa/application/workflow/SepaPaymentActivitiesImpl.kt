// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.libs.fincrime.CounterpartyRef
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.InitiationMode
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningPolicy
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.AmlCasePort
import com.openbank.sepa.application.port.out.FraudScoreCommand
import com.openbank.sepa.application.port.out.FraudScoringPort
import com.openbank.sepa.application.port.out.OpenAmlCaseCommand
import com.openbank.sepa.application.port.out.PaymentLimitAnswer
import com.openbank.sepa.application.port.out.PaymentLimitPort
import com.openbank.sepa.application.port.out.PaymentLimitSettlement
import com.openbank.sepa.application.port.out.PaymentRejectedNoticePort
import com.openbank.sepa.application.port.out.SanctionsScreeningPort
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepa.application.port.out.ScreeningUnavailableException
import com.openbank.sepa.application.port.out.SepaBookingQuery
import com.openbank.sepa.application.port.out.SepaBookingWrites
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.SepaSchemeDispatchPort
import com.openbank.sepa.application.port.out.SettlementPort
import com.openbank.sepa.application.port.out.SettlementUnavailableException
import com.openbank.sepa.domain.model.SchemeVerdict
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaRejectReason
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val PAYMENT_STATUS_CHANGED_EVENT = "sepa.payment.status-changed"
private const val ALERT_SANCTIONS_HIT = "SANCTIONS_HIT"
private const val ALERT_SCREENING_UNAVAILABLE = "SCREENING_UNAVAILABLE"
private const val DEBTOR_MAY_NOT_BE_DEBITED = "debtor account may not be debited"
private const val DEBTOR_NOT_CHECKED = "rejected before transmission: a required check did not complete in time"

@Suppress("LongParameterList", "TooManyFunctions")
@ApplicationScoped
open class SepaPaymentActivitiesImpl @Inject constructor(
    private val paymentRepository: SepaPaymentRepository,
    private val bookingWrites: SepaBookingWrites,
    private val bookingQuery: SepaBookingQuery,
    private val screeningPort: SanctionsScreeningPort,
    private val amlCasePort: AmlCasePort,
    private val fraudScoringPort: FraudScoringPort,
    private val schemeGatewayPort: SchemeGatewayPort,
    private val schemeDispatch: SepaSchemeDispatchPort,
    private val debtorStanding: DebtorStandingCheck,
    private val rejectedNotice: PaymentRejectedNoticePort,
    private val settlementPort: SettlementPort,
    private val clock: Clock,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.sepa.scheme-submission.enabled", defaultValue = "false")
    private val schemeSubmissionEnabled: Boolean,
    private val paymentLimits: PaymentLimitPort = PaymentLimitPort.Disabled,
) : SepaPaymentActivities {

    private val log = Logger.getLogger(SepaPaymentActivitiesImpl::class.java)

    override fun screenPayment(paymentId: UUID): ScreeningDecision = runOnVertxContext {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during screening activity")

        val results = try {
            listOf(
                screeningPort.screen(payment.debtorName, ScreeningRole.DEBTOR, "$paymentId:debtor"),
                screeningPort.screen(payment.creditorName, ScreeningRole.CREDITOR, "$paymentId:creditor"),
            )
        } catch (ex: ScreeningUnavailableException) {
            log.warnf(ex, "Sanctions screening unavailable for payment %s; returning REVIEW", paymentId)
            openCaseQuietly(
                payment = payment,
                riskLevel = AmlCaseSeverity.MEDIUM,
                alertCode = ALERT_SCREENING_UNAVAILABLE,
                detail = ex.message,
                matchedEntity = null,
            )
            return@runOnVertxContext ScreeningDecision.REVIEW
        }

        // openbank_sanctions_screenings_total / openbank_sanctions_hits_total had NO call site
        // anywhere in this class before (issue #5049): sanctions-service itself has no "role"
        // concept of its own (its EntityType is INDIVIDUAL/ORGANIZATION/VESSEL/AIRCRAFT, an
        // orthogonal axis to debtor/creditor), so DomainMetrics.sanctionsScreening/sanctionsHit
        // can only be recorded HERE, by the caller that knows which side of the payment each
        // screened name is. One event per screened entity, not per payment -- results always
        // has exactly one entry per role (debtor, creditor).
        for (result in results) {
            metrics.sanctionsScreening(result.role.name.lowercase())
            val severity = when (result.status) {
                ScreeningMatchStatus.HIT, ScreeningMatchStatus.ESCALATED -> "block"
                ScreeningMatchStatus.POTENTIAL_HIT -> "review"
                ScreeningMatchStatus.CLEAR, ScreeningMatchStatus.WHITELISTED -> null
            }
            if (severity != null) metrics.sanctionsHit(result.role.name.lowercase(), severity)
        }

        val decision = ScreeningPolicy.decide(results)

        if (decision == ScreeningDecision.BLOCK || decision == ScreeningDecision.REVIEW) {
            val nonClear = results.filter {
                it.status != ScreeningMatchStatus.CLEAR && it.status != ScreeningMatchStatus.WHITELISTED
            }
            val detail = nonClear
                .joinToString("; ") { "${it.role} '${it.subject}' ${it.status} score=${it.score}" }
                .ifBlank { "no actionable matches" }
            val riskLevel = if (decision == ScreeningDecision.BLOCK) {
                AmlCaseSeverity.CRITICAL
            } else {
                AmlCaseSeverity.HIGH
            }
            openCaseQuietly(
                payment = payment,
                riskLevel = riskLevel,
                alertCode = ALERT_SANCTIONS_HIT,
                detail = detail,
                matchedEntity = nonClear.firstNotNullOfOrNull { it.matchedEntity },
            )
        }

        decision
    }

    // Issue #3994/#5256: every payload below also carries `sourceService`, so AuditConsumer
    // attributes the row from the producer's own claim (AttributionSource.EVENT) rather than
    // falling through to its topic-derived table — a silent, successful default visible only by
    // grouping `audit_entries` on a live database. The fleet sweep patched only the non-Temporal
    // path (SepaPaymentEvents.kt, a serialised data class); these five hand-built payload strings
    // are the SAME topic (`openbank.sepa.payment.events`, via `events-out`) and were missed
    // because a grep for the quoted key cannot see a data class and a reader of the data class
    // cannot see these strings.
    //
    // #3914: every payload below carries `occurredAt` = the transitioned aggregate's `updatedAt`,
    // which `SepaPayment.transitionTo` stamps with `Instant.now(clock)` AT the state change. That
    // is the business event time; `SepaPaymentOutboxMessage.createdAt` next to it is the outbox
    // ROW's time and is not the same fact. Without the key, AuditConsumer.eventTime() returns null
    // and audit_entries.occurred_at records the consumer's INGEST time as business time — under
    // consumer lag or a replay, arbitrarily wrong. `Instant.toString()` is ISO-8601 with `Z`, which
    // `Instant.parse` accepts. The non-Temporal path (SepaPaymentEvents.kt) was already correct.
    override fun validatePayment(paymentId: UUID): Unit = runOnVertxContext {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during validate activity")
        // Already validated: a retry after the commit, or a new run that finishes a held payment after the
        // history of the first run has expired (#19423).
        if (payment.status == SepaPaymentStatus.VALIDATED) return@runOnVertxContext
        val updated = payment.transitionTo(SepaPaymentStatus.VALIDATED, clock = clock)
        paymentRepository.update(
            payment = updated,
            outboxMessage = SepaPaymentOutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = """{"paymentId":"$paymentId","version":${updated.revision},"status":"VALIDATED",""" +
                    """"occurredAt":"${updated.updatedAt}","sourceService":"$SOURCE_SERVICE"}""",
                createdAt = Instant.now(clock),
            ),
        )
        Unit
    }

    override fun rejectPayment(paymentId: UUID): Unit = runOnVertxContext {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during reject activity")
        val updated = payment.transitionTo(SepaPaymentStatus.REJECTED, SepaRejectReason.SANCTIONS_HIT, clock = clock)
        paymentRepository.update(
            payment = updated,
            outboxMessage = SepaPaymentOutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = """{"paymentId":"$paymentId","version":${updated.revision},""" +
                    """"status":"REJECTED","reason":"SANCTIONS_HIT",""" +
                    """"occurredAt":"${updated.updatedAt}","sourceService":"$SOURCE_SERVICE"}""",
                createdAt = Instant.now(clock),
            ),
        )
        Unit
    }

    override fun shadowFraudScore(paymentId: UUID): Unit = runOnVertxContext {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during fraud score activity")
        val outcome = fraudScoringPort.score(
            FraudScoreCommand(
                amount = payment.amount.amount,
                currency = payment.currency,
                rail = "SEPA",
                accountId = payment.debtorAccountId,
                counterpartyId = null,
                counterparty = CounterpartyRef.fromIban(payment.creditorIban),
                initiationMode = InitiationMode.CUSTOMER_PRESENT,
            ),
        )
        if (outcome.synthetic) {
            // #4221: a payment that was never scored is not a payment that scored clean.
            log.warnf(
                "Fraud scoring UNAVAILABLE for payment %s — synthetic ALLOW, this payment carries no " +
                    "fraud verdict (see openbank_fraud_scoring_degraded{service=\"sepa-payment\"})",
                paymentId,
            )
        } else if (outcome.verdict != FraudVerdict.ALLOW) {
            log.infof(
                "Fraud SHADOW verdict %s (score=%d, rules=%s) for payment %s — observed, not enforced",
                outcome.verdict,
                outcome.score,
                outcome.ruleVersion,
                paymentId,
            )
        }
        Unit
    }

    /** Read on the activity's own thread, before [runOnVertxContext] leaves it. */
    protected open fun progress(): ActivityProgress = ActivityProgress.current()

    override fun submitToScheme(paymentId: UUID): SepaPaymentStatus {
        val progress = progress()
        val status = runOnVertxContext { submitChecked(paymentId, progress) }
        if (status == SepaPaymentStatus.REJECTED) tellCustomer(paymentId)
        return status
    }

    /**
     * Hands the notice to a run of its own ([PaymentRejectedNoticePort]). It blocks, so it is called on the
     * activity's thread, after the rejection is committed. A failure must not fail the activity: the
     * rejection stands whether or not the customer can be told.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun tellCustomer(paymentId: UUID) {
        try {
            rejectedNotice.schedule(paymentId)
        } catch (ex: Exception) {
            log.errorf(ex, "Payment %s was rejected, but the notice to its customer could not be scheduled", paymentId)
        }
    }

    private suspend fun submitChecked(paymentId: UUID, progress: ActivityProgress): SepaPaymentStatus {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during scheme-submission activity")
        if (payment.status != SepaPaymentStatus.VALIDATED && paymentLimits.enabled) {
            retryRecordedLimitSettlement(payment)
        }
        // #13623 re-drive: an ACCEPTED payment whose booking never proved stays PROCESSING with an open
        // booking clock, and nothing else ever calls settlement for it again. Re-entering here (an
        // operator Temporal reset to just before this activity) settles it under the SAME
        // `sepa-settlement-<id>` key, so transaction-service replays an existing booking and never books
        // twice. Keyed on the durable booking clock, not on PROCESSING alone: a PROCESSING row with no
        // tracked obligation (legacy, or a generic status write) was never proven scheme-accepted here.
        // Consequence, deliberately accepted: ANY Temporal retry of this activity on a held payment (the
        // workflow's 3 attempts within 10 minutes, e.g. after a worker restart or timeout that followed the
        // PROCESSING write) now re-settles on its own. That is safe for the same reason: same key, a value date
        // pinned to the due instant, and completion only through the locked, replay-tolerant write.
        if (payment.status == SepaPaymentStatus.PROCESSING) {
            val dueAt = bookingQuery.pendingBookingDueAt(paymentId)
            if (dueAt != null) return settleHeld(payment, paymentId, dueAt)
        }
        if (payment.status != SepaPaymentStatus.VALIDATED) return payment.status

        // #19423: an answer that is already recorded is finished, never asked for again. Independent of
        // the pilot flag, because the payment has left.
        val recorded = schemeDispatch.find(paymentId)
        val answer = recorded?.verdict
        if (answer != null) {
            return applyAnswer(payment, answer, recorded.reasonCode, dueAt = recorded.claimedAt)
        }
        if (!schemeSubmissionEnabled) return payment.status
        // A payment that may have been sent is ended only by the scheme's answer, so its debtor is not
        // checked again: a refusal now would leave it sent and unbooked.
        if (recorded == null || recorded.mayHaveBeenSent) return notClaimed(paymentId)
        return when (val standing = debtorStanding.check(payment)) {
            is AccountStandingLookup.Known ->
                if (standing.mayDebit) {
                    submitOnce(payment)
                } else {
                    rejectUnsent(payment, SepaRejectReason.DEBTOR_ACCOUNT_BLOCKED, DEBTOR_MAY_NOT_BE_DEBITED)
                }

            is AccountStandingLookup.Unavailable -> waitOrGiveUp(payment, progress)
        }
    }

    /**
     * No answer never sends the payment. The attempt fails and is repeated after [DebtorStandingRetry]'s own
     * delay. The last one rejects the payment as a technical failure, because nothing re-drives it by itself.
     */
    private suspend fun waitOrGiveUp(payment: SepaPayment, progress: ActivityProgress): SepaPaymentStatus {
        DebtorStandingRetry.delayAfter(progress)?.let { throw DebtorStandingRetry.failure(payment.id, it) }
        val status = rejectUnsent(payment, SepaRejectReason.TECHNICAL_ERROR, DEBTOR_NOT_CHECKED)
        if (status == SepaPaymentStatus.REJECTED) debtorStanding.recordGivenUp()
        return status
    }

    /**
     * Rejects a payment that was not sent. The write is judged under the row lock, so if another attempt
     * claimed the payment since it was read, the write is refused and that attempt decides the outcome.
     */
    private suspend fun rejectUnsent(
        payment: SepaPayment,
        reason: SepaRejectReason,
        detail: String,
    ): SepaPaymentStatus {
        val rejected = payment.transitionTo(SepaPaymentStatus.REJECTED, reason, detail, clock = clock)
        try {
            paymentRepository.update(rejected, rejectedEvent(rejected))
        } catch (ex: ResourceConflictException) {
            log.warnf(ex, "Payment %s was claimed by another attempt; it is not refused", payment.id)
            return notClaimed(payment.id)
        }
        log.infof("Payment %s rejected before submission: %s", payment.id, detail)
        // An earlier attempt that did not reach the gateway keeps its reservation for the retry.
        paymentLimits.settle(rejected, PaymentLimitSettlement.RELEASE).awaitSuspending()
        return SepaPaymentStatus.REJECTED
    }

    /**
     * A worker may stop after storing the outcome but before the account call.
     * Replay only a durable scheme answer under the original payment id. A
     * booking failure after acceptance can also be REJECTED, so status alone
     * must never release the limit. A tracked payment that ended without a claim was never sent, so a
     * release that failed for it is replayed too. Neither the dispatch nor its claim changes.
     */
    private suspend fun retryRecordedLimitSettlement(payment: SepaPayment) {
        val dispatch = schemeDispatch.find(payment.id) ?: return
        if (!dispatch.tracked) return
        if (dispatch.claimedAt == null) {
            val ended = payment.status == SepaPaymentStatus.REJECTED || payment.status == SepaPaymentStatus.CANCELLED
            if (ended) paymentLimits.settle(payment, PaymentLimitSettlement.RELEASE).awaitSuspending()
            return
        }
        val settlement = when (dispatch.verdict) {
            SchemeVerdict.ACCEPTED -> PaymentLimitSettlement.CONFIRM
            SchemeVerdict.REJECTED -> PaymentLimitSettlement.RELEASE
            null -> return
        }
        paymentLimits.settle(payment, settlement).awaitSuspending()
    }

    /**
     * Claims the payment, then calls the scheme (#19423). The claim is committed first, so whatever
     * happens next (a failed write, a timeout, a cancelled or killed worker) no later attempt submits
     * again. Only the gateway's proof that nothing was sent releases it. Any other exception, including
     * cancellation, leaves the claim in place and reaches Temporal, whose retry then finds the claim.
     */
    private suspend fun submitOnce(payment: SepaPayment): SepaPaymentStatus {
        // PostgreSQL keeps microseconds; release and recordVerdict match the stored value exactly.
        val claimedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        if (!schemeDispatch.claim(payment.id, claimedAt)) return notClaimed(payment.id)

        // Only the claim owner may change the reservation. A losing retry may be racing a live submission.
        val limit = paymentLimits.reserve(payment).awaitSuspending()
        when (limit) {
            PaymentLimitAnswer.REFUSED -> return releaseClaimAndReject(payment, claimedAt, "PAYMENT_LIMIT")
            PaymentLimitAnswer.UNAVAILABLE -> {
                schemeDispatch.release(payment.id, claimedAt)
                return payment.status
            }
            PaymentLimitAnswer.RESERVED, PaymentLimitAnswer.BYPASSED -> Unit
        }

        val outcome = try {
            schemeGatewayPort.submit(payment)
        } catch (ex: SchemeGatewayUnavailableException) {
            if (ex.requestLeftThisProcess) {
                log.errorf(
                    ex,
                    "Payment %s may have reached the scheme without a recorded answer; holding in VALIDATED. " +
                        "It is not submitted again: reconcile it with the scheme",
                    payment.id,
                )
            } else {
                schemeDispatch.release(payment.id, claimedAt)
                log.warnf(ex, "Scheme gateway not reached for payment %s; nothing sent, VALIDATED", payment.id)
            }
            return SepaPaymentStatus.VALIDATED
        }

        if (!outcome.transmitted) {
            val rejected = releaseClaimAndReject(payment, claimedAt, outcome.reasonCode)
            if (rejected == SepaPaymentStatus.REJECTED) {
                paymentLimits.settle(payment, PaymentLimitSettlement.RELEASE).awaitSuspending()
            }
            return rejected
        }
        val answer = if (outcome.accepted) SchemeVerdict.ACCEPTED else SchemeVerdict.REJECTED
        recordAnswer(payment.id, claimedAt, answer, outcome.reasonCode)
        return applyAnswer(payment, answer, outcome.reasonCode, dueAt = claimedAt)
    }

    /**
     * Nothing was sent, so the claim is given back before the rejection: a payment whose claim is held
     * may only be rejected by the scheme's own answer, and the write would be refused. A lost claim
     * means another writer owns the payment now.
     */
    private suspend fun releaseClaimAndReject(
        payment: SepaPayment,
        claimedAt: Instant,
        reasonCode: String?,
    ): SepaPaymentStatus {
        if (!schemeDispatch.release(payment.id, claimedAt)) return notClaimed(payment.id)
        return reject(payment, reasonCode, transmitted = false)
    }

    private suspend fun notClaimed(paymentId: UUID): SepaPaymentStatus {
        val status = paymentRepository.findById(paymentId)?.status
            ?: error("Payment $paymentId not found after a refused scheme claim")
        if (status == SepaPaymentStatus.VALIDATED) {
            log.errorf(
                "Payment %s may already have been sent to the scheme; holding in VALIDATED. " +
                    "It is not submitted again: reconcile it with the scheme",
                paymentId,
            )
        }
        return status
    }

    /**
     * Stores the answer on its own, so that a failure of the lifecycle write that follows can be finished
     * by a later attempt. That write stores the answer too, so a failure here is only logged: the payment
     * is held for an operator only when both writes fail.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun recordAnswer(paymentId: UUID, claimedAt: Instant, answer: SchemeVerdict, reasonCode: String?) {
        try {
            schemeDispatch.recordVerdict(paymentId, claimedAt, answer, reasonCode)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            log.errorf(ex, "Scheme answer %s for payment %s was not recorded on its own", answer, paymentId)
        }
    }

    private suspend fun applyAnswer(
        payment: SepaPayment,
        answer: SchemeVerdict,
        reasonCode: String?,
        dueAt: Instant?,
    ): SepaPaymentStatus = when (answer) {
        SchemeVerdict.ACCEPTED -> {
            paymentLimits.settle(payment, PaymentLimitSettlement.CONFIRM).awaitSuspending()
            settleAfterAcceptance(payment, payment.id, dueAt)
        }
        SchemeVerdict.REJECTED -> {
            val rejected = reject(payment, reasonCode, transmitted = true)
            paymentLimits.settle(payment, PaymentLimitSettlement.RELEASE).awaitSuspending()
            rejected
        }
    }

    private suspend fun reject(payment: SepaPayment, reasonCode: String?, transmitted: Boolean): SepaPaymentStatus {
        val source = if (transmitted) "scheme reject (pacs.002)" else "rejected before submission"
        val rejected = payment.transitionTo(
            SepaPaymentStatus.REJECTED,
            mapSchemeReason(reasonCode),
            "$source: ${reasonCode ?: "unspecified"}",
            clock = clock,
        )
        val event = rejectedEvent(rejected)
        if (transmitted) {
            schemeDispatch.rejectByScheme(rejected, event)
        } else {
            paymentRepository.update(rejected, event)
        }
        return SepaPaymentStatus.REJECTED
    }

    /** Carries no reject reason. */
    private fun rejectedEvent(rejected: SepaPayment) = SepaPaymentOutboxMessage(
        aggregateId = rejected.id,
        eventType = PAYMENT_STATUS_CHANGED_EVENT,
        payload = """{"paymentId":"${rejected.id}","version":${rejected.revision},"status":"REJECTED",""" +
            """"occurredAt":"${rejected.updatedAt}","sourceService":"$SOURCE_SERVICE"}""",
        createdAt = Instant.now(clock),
    )

    /**
     * ADR-0108: persist PROCESSING, call transaction-service to book funds, then advance to COMPLETED.
     * Fail-open: if settlement is unavailable the payment stays in PROCESSING for retry.
     *
     * [recordedDueAt] pins the booking clock and value date to the durable submission time. Finishing
     * immediately or after recovery must use the same date, even if acceptance crosses midnight.
     */
    private suspend fun settleAfterAcceptance(
        payment: SepaPayment,
        paymentId: UUID,
        recordedDueAt: Instant?,
    ): SepaPaymentStatus {
        val processing = payment.transitionTo(SepaPaymentStatus.PROCESSING, clock = clock)
        val dueAt = recordedDueAt ?: processing.updatedAt
        bookingWrites.acceptForBooking(
            payment = processing,
            outbox = SepaPaymentOutboxMessage(
                aggregateId = processing.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = """{"paymentId":"$paymentId","version":${processing.revision},"status":"PROCESSING",""" +
                    """"occurredAt":"${processing.updatedAt}","sourceService":"$SOURCE_SERVICE"}""",
                createdAt = Instant.now(clock),
            ),
            dueAt = dueAt,
        )
        // dueAt is exactly the instant acceptForBooking records as booking_first_due_at.
        return settleHeld(processing, paymentId, dueAt)
    }

    /** Book an accepted PROCESSING payment; any unproven answer holds it in PROCESSING with its clock open. */
    private suspend fun settleHeld(processing: SepaPayment, paymentId: UUID, acceptedAt: Instant): SepaPaymentStatus {
        val settled = try {
            settlementPort.settle(processing, acceptedAt)
        } catch (ex: SettlementUnavailableException) {
            log.warnf(ex, "Settlement unavailable for payment %s; holding in PROCESSING", paymentId)
            return SepaPaymentStatus.PROCESSING
        }
        return if (settled.settled && settled.transactionId != null) {
            // SettlementAdapter validated this exact request/response. A return may have committed
            // while that network call was outstanding; never write the old processing revision.
            val completed = paymentRepository.completeSettlement(
                requestedPayment = processing,
                transactionId = settled.transactionId,
                completedAt = Instant.now(clock),
            ) { current ->
                SepaPaymentOutboxMessage(
                    aggregateId = paymentId,
                    eventType = PAYMENT_STATUS_CHANGED_EVENT,
                    payload = """{"paymentId":"$paymentId","version":${current.revision},"status":"COMPLETED",""" +
                        """"occurredAt":"${current.updatedAt}","sourceService":"$SOURCE_SERVICE"}""",
                    createdAt = current.updatedAt,
                )
            }
            completed.status
        } else {
            log.warnf("Settlement returned not-settled for payment %s; holding in PROCESSING", paymentId)
            SepaPaymentStatus.PROCESSING
        }
    }

    /** Maps an ISO 20022 `ExternalStatusReason1Code` from the scheme onto a [SepaRejectReason]. */
    private fun mapSchemeReason(code: String?): SepaRejectReason = when (code) {
        "PAYMENT_LIMIT" -> SepaRejectReason.AMOUNT_LIMIT_EXCEEDED
        "AC04" -> SepaRejectReason.BENEFICIARY_ACCOUNT_CLOSED
        "AC06" -> SepaRejectReason.ACCOUNT_FROZEN
        "RC01" -> SepaRejectReason.INVALID_BIC
        "RR04" -> SepaRejectReason.AML_HOLD
        else -> SepaRejectReason.TECHNICAL_ERROR
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun openCaseQuietly(
        payment: SepaPayment,
        riskLevel: AmlCaseSeverity,
        alertCode: String,
        detail: String?,
        matchedEntity: String?,
    ) {
        try {
            amlCasePort.openCase(
                OpenAmlCaseCommand(
                    idempotencyKey = "aml-${payment.id}-$alertCode",
                    paymentId = payment.id,
                    debtorAccountId = payment.debtorAccountId,
                    customerReference = "${payment.debtorName} / ${payment.debtorIban}",
                    riskLevel = riskLevel,
                    alertCode = alertCode,
                    alertDetail = detail,
                    matchedEntity = matchedEntity,
                ),
            )
        } catch (ex: CancellationException) {
            // Cancelled, not failed: the next attempt opens the case under the same idempotency key.
            throw ex
        } catch (ex: Exception) {
            log.errorf(ex, "Failed to open AML case (%s) for payment %s", alertCode, payment.id)
        }
    }

    /**
     * Run a reactive (Hibernate Reactive / Mutiny) suspend [block] on a Vert.x duplicated context.
     *
     * Temporal activity methods are dispatched on a Temporal worker thread, which has **no** current
     * Vert.x context. A naive `runBlocking { panache.withSession { ... } }` therefore fails with
     * `IllegalStateException: No current Vertx context found` — the reactive Panache session cannot be
     * opened. (Surfaced by the ADR-0104 D3 sandbox e2e: every SEPA payment stuck at RECEIVED because
     * the `ScreenPayment` activity could not query the DB.)
     *
     * [runOnSafeVertxContext] runs [block] on a fresh duplicated context and blocks the worker thread until
     * it completes. It also brings the block back to that context after a call that completes on another
     * thread (a retried scheme or settlement call), so the write that follows is accepted (#18759).
     */
    protected open fun <T> runOnVertxContext(block: suspend () -> T): T = runOnSafeVertxContext(block)
}

/**
 * This service's audit attribution (issue #3994/#5256) — the module directory without the
 * `openbank-` prefix, matching `SepaPaymentEvents.kt`'s non-Temporal payloads and the value
 * audit-service's own topic table maps `openbank.sepa.payment.events` to.
 */
private const val SOURCE_SERVICE = "sepa-payment"
