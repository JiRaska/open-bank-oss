// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.admission.DomesticScreeningScope
import com.openbank.domestic.application.port.out.AccountIdLookup
import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.AmlCasePort
import com.openbank.domestic.application.port.out.CustomerNotificationPort
import com.openbank.domestic.application.port.out.DebtorStanding
import com.openbank.domestic.application.port.out.DomesticBookingWrites
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.FraudEnforcementMetricsPort
import com.openbank.domestic.application.port.out.FraudScoreCommand
import com.openbank.domestic.application.port.out.FraudScoringPort
import com.openbank.domestic.application.port.out.OpenAmlCaseCommand
import com.openbank.domestic.application.port.out.PaymentFailedNoticeRetryPort
import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.SanctionsScreeningPort
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeGatewayUnavailableException
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.domestic.application.port.out.ScreeningUnavailableException
import com.openbank.domestic.application.port.out.SettlementPort
import com.openbank.domestic.application.port.out.SettlementRefusedException
import com.openbank.domestic.application.port.out.SettlementUnavailableException
import com.openbank.domestic.application.port.out.customerSafeReason
import com.openbank.domestic.application.port.out.mayTellOwner
import com.openbank.domestic.application.usecase.CzechDomesticIban
import com.openbank.domestic.application.usecase.PaymentLimitGuard
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val PAYMENT_STATUS_CHANGED_EVENT = "domestic.payment.status-changed"
private const val ALERT_SANCTIONS_HIT = "SANCTIONS_HIT"
private const val ALERT_SCREENING_UNAVAILABLE = "SCREENING_UNAVAILABLE"
private const val ALERT_FRAUD_REVIEW = "FRAUD_REVIEW"
private const val DEBTOR_MAY_NOT_BE_DEBITED = "debtor account may not be debited"
private const val NOT_FINISHED = "rejected before transmission: processing did not finish in time"
private const val DEBTOR_NOT_CHECKED = "rejected before transmission: a required check did not complete in time"

private const val OVER_PAYMENT_LIMIT = "rejected before transmission: over the payment limit of the account"
private const val NO_LIMIT_IN_CURRENCY =
    "rejected before transmission: the account has no payment limit in this currency"

private fun limitUnavailable(paymentId: UUID, delay: Duration) = ApplicationFailure.newFailureWithCauseAndDelay(
    "Payment $paymentId is not submitted: its payment limit could not be reserved",
    "PaymentLimitUnavailable",
    null,
    delay,
)

/** As long as one settlement attempt, which asks the same question. */
private const val PAYEE_LOOKUP_TIMEOUT_MS = 8_000L

// TooManyFunctions: one over detekt's threshold since #8432 added the private notification helper.
// The activities are a Temporal contract — one method per workflow step — so splitting the class to
// satisfy a count would put steps of one workflow in two places.
@Suppress("LongParameterList", "TooManyFunctions")
@ApplicationScoped
open class DomesticPaymentActivitiesImpl(
    private val paymentRepository: DomesticPaymentRepository,
    private val bookingWrites: DomesticBookingWrites,
    private val eventPublisher: DomesticPaymentEventPublisher,
    private val screeningPort: SanctionsScreeningPort,
    private val amlCasePort: AmlCasePort,
    private val fraudScoringPort: FraudScoringPort,
    private val schemeGatewayPort: SchemeGatewayPort,
    private val settlementPort: SettlementPort,
    private val accountLookupPort: AccountLookupPort,
    private val customerNotificationPort: CustomerNotificationPort,
    private val clock: Clock,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.domestic.scheme-submission.enabled", defaultValue = "false")
    private val schemeSubmissionEnabled: Boolean,
    private val fraudEnforcementMetrics: FraudEnforcementMetricsPort,
    // #4403: read HERE, by the activity, so a workflow replay never depends on config. Off by
    // default; turning it on is a risk-team decision after shadow calibration (ADR-0084 §4.2).
    @ConfigProperty(name = "openbank.domestic.fraud.enforcement-enabled", defaultValue = "false")
    private val fraudEnforcementEnabled: Boolean,
    private val debtorStanding: DebtorStandingCheck,
    private val noticeRetry: PaymentFailedNoticeRetryPort,
    private val paymentLimits: PaymentLimitGuard,
) : DomesticPaymentActivities {

    private val log = Logger.getLogger(DomesticPaymentActivitiesImpl::class.java)

    protected open fun <T> vtx(block: suspend () -> T): T = runOnSafeVertxContext(block)

    /** Read on the activity's own thread, before [vtx] leaves it. */
    protected open fun currentAttempt(): ActivityAttempt = ActivityAttempt.current()

    override fun screenPayment(paymentId: UUID): ScreeningDecision = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during screening activity")

        screenNames(payment, key = "$paymentId", caseScope = "") ?: ScreeningDecision.REVIEW
    }

    override fun screenReleasedPayment(paymentId: UUID): ScreeningDecision? {
        val screening = AdmissionEvaluation.current()
        val run = AdmissionEvaluation.run()
        return vtx {
            val payment = paymentRepository.findById(paymentId)
                ?: error("Payment $paymentId not found during screening after a fraud hold")
            if (payment.status != DomesticPaymentStatus.VALIDATED) return@vtx ScreeningDecision.CLEAR
            screenNames(payment, key = "$paymentId:$screening", caseScope = "-release-$run")
        }
    }

    /**
     * Screens both names under [key] and opens the case of whatever stops the payment. Null when
     * sanctions-service gave no answer. sanctions-service answers a repeated key with the screening it stored.
     * aml-service answers a repeated case key with the case it has, open or closed, so [caseScope] ends the key
     * and sets the cases of one screening step apart from those of another.
     */
    private suspend fun screenNames(payment: DomesticPayment, key: String, caseScope: String): ScreeningDecision? {
        if (!DomesticScreeningScope.isScreened(payment.transferScope)) {
            log.infof("%s transfer %s — sanctions screening skipped (SDD)", payment.transferScope, payment.id)
            return ScreeningDecision.CLEAR
        }

        val screened = try {
            listOf(
                screeningPort.screen(payment.debtorName, ScreeningRole.DEBTOR, "$key:debtor"),
                screeningPort.screen(payment.creditorName, ScreeningRole.CREDITOR, "$key:creditor"),
            )
        } catch (ex: ScreeningUnavailableException) {
            log.warnf(ex, "Sanctions screening unavailable for payment %s; it is not sent", payment.id)
            openCaseQuietly(payment, AmlCaseSeverity.MEDIUM, ALERT_SCREENING_UNAVAILABLE, ex.message, null, caseScope)
            return null
        }

        val results = screened.map { it.result }
        // Issue #5049: openbank_sanctions_screenings_total / openbank_sanctions_hits_total had NO
        // call site anywhere in this class -- see SepaPaymentActivitiesImpl.screenPayment for why
        // sanctions-service itself cannot record these (no "role" concept of its own).
        for (result in results) {
            metrics.sanctionsScreening(result.role.name.lowercase())
            val severity = when (result.status) {
                ScreeningMatchStatus.HIT, ScreeningMatchStatus.ESCALATED -> "block"
                ScreeningMatchStatus.POTENTIAL_HIT -> "review"
                ScreeningMatchStatus.CLEAR, ScreeningMatchStatus.WHITELISTED -> null
            }
            if (severity != null) metrics.sanctionsHit(result.role.name.lowercase(), severity)
        }

        val decision = DomesticScreeningScope.decide(payment.transferScope, screened)
        if (decision == ScreeningDecision.BLOCK || decision == ScreeningDecision.REVIEW) {
            openSanctionsCase(payment, screened, decision, caseScope)
        }
        return decision
    }

    private suspend fun openSanctionsCase(
        payment: DomesticPayment,
        screened: List<ScreenedName>,
        decision: ScreeningDecision,
        caseScope: String,
    ) {
        val incomplete = if (screened.any { it.truncated == true }) "; match list incomplete" else ""
        val nonClear = screened.map { it.result }.filter {
            it.status != ScreeningMatchStatus.CLEAR && it.status != ScreeningMatchStatus.WHITELISTED
        }
        val detail = nonClear
            .joinToString("; ") { "${it.role} '${it.subject}' ${it.status} score=${it.score}" }
            .ifBlank { "no actionable matches" } + incomplete
        val riskLevel = if (decision == ScreeningDecision.BLOCK) AmlCaseSeverity.CRITICAL else AmlCaseSeverity.HIGH
        openCaseQuietly(
            payment,
            riskLevel,
            ALERT_SANCTIONS_HIT,
            detail,
            nonClear.firstNotNullOfOrNull {
                it.matchedEntity
            },
            caseScope,
        )
    }

    override fun validatePayment(paymentId: UUID): Unit = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during validate activity")
        // RECEIVED is the only status that may become VALIDATED, so on a payment that already
        // moved past this step there is nothing to do. Without the early return a re-drive of a
        // stranded payment dies here on "Invalid domestic payment status transition" and never
        // reaches settlePayment — which is the step that would actually recover it, and which is
        // idempotent (payment-scoped key; a replay returns the existing transaction). submitScheme
        // and settlePayment below both carry the same guard; validate was the one that did not (#4182).
        if (payment.status != DomesticPaymentStatus.RECEIVED) return@vtx Unit
        refuseAwaitingAdmission(payment)
        val updated = payment.transitionTo(DomesticPaymentStatus.VALIDATED, clock = clock)
        paymentRepository.update(
            payment = updated,
            outboxMessage = OutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
            ),
        )
        Unit
    }

    override fun rejectPayment(paymentId: UUID): Unit = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during reject activity")
        refuseAwaitingAdmission(payment)
        val updated = payment.transitionTo(
            targetStatus = DomesticPaymentStatus.REJECTED,
            reason = DomesticRejectReason.SANCTIONS_HIT,
            clock = clock,
        )
        paymentRepository.update(
            payment = updated,
            outboxMessage = OutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
            ),
        )
        Unit
    }

    /**
     * Tell the owner their payment did not go — best effort, and only for a SCHEME rejection.
     *
     * **Never called from [rejectPayment].** That activity is the sanctions-screening BLOCK path
     * and always records [DomesticRejectReason.SANCTIONS_HIT]; telling the customer their payment
     * was stopped by a financial-crime control is tipping-off. Whether they should instead receive
     * a neutral "we could not complete this, please contact us" is a compliance decision, not a
     * mapping — see #8432. [mayTellOwner] holds the same line for a scheme code that maps to one of
     * those reasons.
     *
     * The recipient is the account OWNER, not [DomesticPayment.actorId]: for a delegated payment
     * the actor is the dispositor, and it is the owner whose money did not move.
     *
     * If the owner cannot be resolved now, which is the rule while account-service is down, or the notice cannot
     * be handed over, a run of its own repeats it ([PaymentFailedNoticeRetryPort]).
     *
     * Failure is swallowed. A notification that cannot be published must never fail the activity —
     * Temporal would retry it, and the retry would re-run bookkeeping for a verdict already
     * recorded.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun notifyPaymentFailed(payment: DomesticPayment, reason: DomesticRejectReason?) {
        if (!mayTellOwner(reason)) {
            log.warnf("Payment %s was rejected without a customer notice; what to tell is a staff decision", payment.id)
            return
        }
        try {
            val ownerPartyId = accountLookupPort.findPartyByAccountId(payment.debtorAccountId)
            if (ownerPartyId != null) {
                customerNotificationPort.notifyPaymentFailed(
                    paymentId = payment.id,
                    partyId = ownerPartyId,
                    amount = payment.amount.amount,
                    currency = payment.currency,
                    reason = customerSafeReason(reason),
                )
                return
            }
            log.warnf("Payment %s was rejected but its account owner could not be resolved", payment.id)
        } catch (e: Exception) {
            log.warnf(e, "Payment %s was rejected but the customer notice could not be handed over", payment.id)
        }
        try {
            withContext(Dispatchers.IO) { noticeRetry.schedule(payment.id) }
        } catch (e: Exception) {
            log.warnf(e, "Payment %s rejection recorded but the customer notification failed (#8432)", payment.id)
        }
    }

    override fun shadowFraudScore(paymentId: UUID): Unit = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during fraud score activity")
        val outcome = fraudScoringPort.score(
            FraudScoreCommand(
                amount = payment.amount.amount,
                currency = payment.currency,
                rail = "DOMESTIC",
                accountId = payment.debtorAccountId,
                counterpartyId = null,
            ),
        )
        if (outcome.synthetic) {
            // #4221: the fail-open fallback used to land here as an ordinary ALLOW and say nothing.
            // A payment that was never scored is not a payment that scored clean, and this is the
            // only place that difference is recorded per payment.
            log.warnf(
                "Fraud scoring UNAVAILABLE for payment %s — synthetic ALLOW, this payment carries no " +
                    "fraud verdict (see openbank_fraud_scoring_degraded{service=\"domestic\"})",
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

    override fun fraudGate(paymentId: UUID): FraudGateAction = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during fraud gate activity")
        val outcome = fraudScoringPort.score(
            FraudScoreCommand(
                amount = payment.amount.amount,
                currency = payment.currency,
                rail = "DOMESTIC",
                accountId = payment.debtorAccountId,
                counterpartyId = null,
            ),
        )
        val wouldDo = FraudGatePolicy.wouldDo(outcome)
        val action = FraudGatePolicy.effective(outcome, fraudEnforcementEnabled)
        fraudEnforcementMetrics.recordDecision(wouldDo, enforced = fraudEnforcementEnabled)
        if (wouldDo != FraudGateAction.PROCEED) {
            log.infof(
                "Fraud gate %s for payment %s (verdict=%s, score=%d, rules=%s, synthetic=%s, mode=%s)",
                wouldDo,
                paymentId,
                outcome.verdict,
                outcome.score,
                outcome.ruleVersion,
                outcome.synthetic,
                if (fraudEnforcementEnabled) "enforced" else "shadow",
            )
        }
        if (action == FraudGateAction.HOLD) {
            fraudEnforcementMetrics.recordHold(
                if (outcome.synthetic) FraudHoldBasis.SCORING_UNAVAILABLE else FraudHoldBasis.VERDICT,
            )
            // The review case an analyst works from (the existing case store, as ADR-0084 §4.2
            // used before #4221). A failure to open it is swallowed: the hold then times out into
            // REJECT, so a missing case can delay a payment but never pass one.
            openCaseQuietly(
                payment = payment,
                riskLevel = AmlCaseSeverity.HIGH,
                alertCode = ALERT_FRAUD_REVIEW,
                detail = "fraud verdict ${outcome.verdict} score=${outcome.score} synthetic=${outcome.synthetic}",
                matchedEntity = null,
            )
        }
        action
    }

    override fun rejectForFraud(paymentId: UUID, cause: FraudRejectCause): Unit = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during fraud reject activity")
        if (payment.status == DomesticPaymentStatus.REJECTED) return@vtx
        refuseAwaitingAdmission(payment)
        val updated = payment.transitionTo(
            targetStatus = DomesticPaymentStatus.REJECTED,
            reason = DomesticRejectReason.FRAUD_SUSPECTED,
            clock = clock,
        )
        paymentRepository.update(
            payment = updated,
            outboxMessage = OutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
            ),
        )
        // Deliberately no notifyPaymentFailed and no rejectDetail: the cause stays internal (log +
        // metric) because telling the customer why is tipping-off, as on the sanctions path.
        log.infof("Payment %s REJECTED by the fraud gate (cause=%s)", paymentId, cause)
        fraudEnforcementMetrics.recordRejection(cause)
        Unit
    }

    override fun submitScheme(paymentId: UUID): DomesticPaymentStatus {
        val attempt = currentAttempt()
        return vtx { submitOnce(paymentId, attempt) }
    }

    private suspend fun submitOnce(paymentId: UUID, attempt: ActivityAttempt): DomesticPaymentStatus {
        if (!schemeSubmissionEnabled) return DomesticPaymentStatus.VALIDATED
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during submitScheme activity")
        if (payment.status != DomesticPaymentStatus.VALIDATED) {
            paymentLimits.reconcile(payment)
            return payment.status
        }
        refuseAwaitingAdmission(payment)
        // Before the claim, so the marker never asserts a dispatch that did not happen. A payment that
        // already carries the marker may have been sent: it is for the claim below, never for a rejection.
        if (payment.schemeDispatchedAt == null) {
            refusedByStanding(payment, attempt)?.let { return it }
            refusedByPayee(payment)?.let { return it }
            // Last, so a payment refused above never takes part of the limit.
            refusedByLimit(payment, attempt)?.let { return it }
        }

        // #4218. VALIDATED alone does not mean "not yet submitted": until this guard existed, a
        // failure of the status write AFTER a successful submit was caught below and logged as
        // "holding in VALIDATED", leaving a live clearing item behind a row that claimed nothing
        // was sent. A re-drive then read that row and submitted a SECOND clearing item for one
        // payment — nothing downstream dedups it (no idempotency key on the pacs.008, and
        // clearing-simulator does not dedup at all). The marker is what tells the two states apart.
        //
        // Held rather than progressed on purpose: we know a pacs.008 went out, not what the scheme
        // said about it, and guessing either way is worse than stopping. Recovering it is an
        // operator action against the scheme's own record — see the index this migration adds.
        // The claim IS the guard, and it has to be one statement. Reading `schemeDispatchedAt`
        // here and writing it below would leave a window where two attempts both see null, both
        // pass, and both submit — the duplicate clearing item this whole change exists to prevent.
        // The database arbitrates; `false` means we lost the race and must not send anything.
        //
        // Claimed BEFORE the call, so it survives any failure after it. Held rather than progressed
        // on purpose: we know a pacs.008 went out, not what the scheme said about it, and guessing
        // either way is worse than stopping. Recovering it is an operator action against the
        // scheme's own record — see the index the migration adds.
        if (!paymentRepository.claimSchemeDispatch(paymentId, Instant.now(clock))) {
            return statusAfterRefusedClaim(paymentId)
        }

        // The catch covers the GATEWAY CALL ONLY (#4218). It used to wrap the status write below as
        // well, which is what merged "never submitted" with "submitted, bookkeeping failed".
        val outcome = try {
            schemeGatewayPort.submit(payment)
        } catch (ex: SchemeGatewayUnavailableException) {
            // Ordinary "scheme is down": the gateway proved the request never left, so this payment
            // has no clearing item and must stay re-drivable. Anything ambiguous keeps the marker
            // and therefore stops here for good — the deliberate trade of a visible strand against
            // a duplicate payment.
            if (ex.requestLeftThisProcess) {
                log.ambiguousDispatch(paymentId, ex)
            } else {
                paymentRepository.clearSchemeDispatch(paymentId)
                log.warnf(ex, "Scheme gateway unreachable for payment %s; holding in VALIDATED", paymentId)
            }
            return DomesticPaymentStatus.VALIDATED
        } catch (@Suppress("TooGenericExceptionCaught") ex: Exception) {
            // SchemeGatewayPort's contract is fail-closed, so reaching here means the adapter itself
            // broke its contract. That tells us nothing about whether the pacs.008 was delivered, so
            // it is the ambiguous case: hold, keep the marker, never re-submit.
            log.ambiguousDispatch(paymentId, ex)
            return DomesticPaymentStatus.VALIDATED
        }

        // What follows is local bookkeeping of a verdict we already hold. It is deliberately
        // NOT inside a catch: swallowing a failure here is exactly what merged "never submitted"
        // with "submitted, bookkeeping failed". Let it propagate — Temporal retries the activity,
        // and the marker above makes that retry safe.
        return recordSchemeVerdict(payment, outcome)
    }

    /**
     * ADR-0374 D4: the debtor account must be one that may be debited now. Null means go on.
     *
     * No answer never sends the payment. The attempt fails and is repeated after [DebtorStandingRetry]'s own
     * delay; the last one rejects the payment as a technical failure, because nothing re-drives a payment
     * left VALIDATED and a delegated spend would stay reserved with it.
     */
    private suspend fun refusedByStanding(payment: DomesticPayment, attempt: ActivityAttempt): DomesticPaymentStatus? =
        when (debtorStanding.check(payment.id, payment.debtorAccountId)) {
            DebtorStanding.MAY_DEBIT -> null
            DebtorStanding.MAY_NOT_DEBIT ->
                rejectUnsent(payment, DomesticRejectReason.DEBTOR_ACCOUNT_BLOCKED, DEBTOR_MAY_NOT_BE_DEBITED)
            DebtorStanding.UNAVAILABLE -> {
                DebtorStandingRetry.nextDelay(attempt)
                    ?.let { delay -> throw DebtorStandingRetry.failure(payment.id, attempt, delay) }
                rejectUnsent(payment, DomesticRejectReason.TECHNICAL_ERROR, DEBTOR_NOT_CHECKED)
                    .also { debtorStanding.recordGivenUp() }
            }
        }

    /**
     * ADR-0374 D5: reserves the payment's part of the debtor account's limits. Null means go on. No answer is
     * handled as in [refusedByStanding]. The reservation stays while the outcome of the payment is unclear.
     */
    private suspend fun refusedByLimit(payment: DomesticPayment, attempt: ActivityAttempt): DomesticPaymentStatus? =
        when (paymentLimits.reserve(payment)) {
            null, PaymentLimitAnswer.RESERVED -> null
            PaymentLimitAnswer.OVER_LIMIT ->
                rejectUnsent(payment, DomesticRejectReason.AMOUNT_LIMIT_EXCEEDED, OVER_PAYMENT_LIMIT)
            PaymentLimitAnswer.OTHER_CURRENCY ->
                rejectUnsent(payment, DomesticRejectReason.AMOUNT_LIMIT_EXCEEDED, NO_LIMIT_IN_CURRENCY)
            PaymentLimitAnswer.UNAVAILABLE -> {
                DebtorStandingRetry.nextDelay(attempt)?.let { delay -> throw limitUnavailable(payment.id, delay) }
                rejectUnsent(payment, DomesticRejectReason.TECHNICAL_ERROR, DEBTOR_NOT_CHECKED)
            }
        }

    /** #19345, #19363: an in-house payee that does not exist or cannot be credited. Null means go on. */
    private suspend fun refusedByPayee(payment: DomesticPayment): DomesticPaymentStatus? {
        val reasonCode = when (accountLookupPort.inHousePayeeRefusal(payment)) {
            InHousePayeeRefusal.MISSING -> "AC01"
            InHousePayeeRefusal.NOT_CREDITABLE -> "AC04"
            InHousePayeeRefusal.NONE -> return null
        }
        val verdict = SchemeSubmissionOutcome(accepted = false, reasonCode = reasonCode, transmitted = false)
        return rejectUnsent(payment, rejectReasonFor(reasonCode), rejectDetailFor(verdict))
    }

    /** Writes the scheme's verdict and opens the booking obligation if it accepted. A failure here propagates. */
    private suspend fun recordSchemeVerdict(
        payment: DomesticPayment,
        outcome: SchemeSubmissionOutcome,
    ): DomesticPaymentStatus {
        val (nextStatus, reason) = if (outcome.accepted) {
            DomesticPaymentStatus.SENT_TO_CLEARING to null
        } else {
            DomesticPaymentStatus.REJECTED to rejectReasonFor(outcome.reasonCode)
        }
        val rejectDetail = if (nextStatus == DomesticPaymentStatus.REJECTED) rejectDetailFor(outcome) else null
        // #16772: a verdict reached locally sent nothing, so the marker claimed above must not
        // keep asserting a dispatch. Cleared before the status write: if that write fails,
        // Temporal retries, re-claims, and the adapter answers the same local AC01 again.
        if (!outcome.transmitted) paymentRepository.clearSchemeDispatch(payment.id)
        val updated = payment.transitionTo(nextStatus, reason, rejectDetail, clock = clock)
        val event = OutboxMessage(
            aggregateId = updated.id,
            eventType = PAYMENT_STATUS_CHANGED_EVENT,
            payload = eventPublisher.statusChangedPayload(payment, updated),
        )
        if (outcome.accepted) {
            // Commit the booking obligation before the next activity or any provider call.
            bookingWrites.acceptForBooking(updated, event)
        } else {
            paymentRepository.update(updated, event)
        }
        // After the verdict is stored: a failed write must not give the amount back.
        if (outcome.accepted) paymentLimits.confirm(updated) else paymentLimits.release(updated)
        if (nextStatus == DomesticPaymentStatus.REJECTED) {
            notifyPaymentFailed(updated, reason)
        }
        return nextStatus
    }

    /** The claim is refused for a payment already claimed, or no longer VALIDATED: answer what the row says. */
    private suspend fun statusAfterRefusedClaim(paymentId: UUID): DomesticPaymentStatus {
        val current = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found after a refused dispatch claim")
        val status = current.status
        if (status == DomesticPaymentStatus.VALIDATED) {
            log.errorf(
                "Payment %s is VALIDATED but the scheme dispatch is already claimed — " +
                    "NOT re-submitting (#4218). A clearing item may exist without a recorded " +
                    "outcome; reconcile against the scheme before releasing this payment.",
                paymentId,
            )
        } else {
            paymentLimits.reconcile(current)
            log.warnf("Payment %s became %s before its dispatch claim; not submitting", paymentId, status)
        }
        return status
    }

    /**
     * #19345: nothing was sent, so no dispatch marker and no booking clock; the payer is told what
     * [customerSafeReason] allows for [reason], which names no control.
     * If another attempt claims the dispatch first, the write throws and the retry reads the row again.
     * With [tellOwner] false nobody is told, whatever the reason.
     */
    private suspend fun rejectUnsent(
        payment: DomesticPayment,
        reason: DomesticRejectReason,
        detail: String?,
        tellOwner: Boolean = true,
    ): DomesticPaymentStatus {
        val updated = payment.transitionTo(DomesticPaymentStatus.REJECTED, reason, detail, clock = clock)
        paymentRepository.rejectUndispatched(
            updated,
            OutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
            ),
        )
        log.infof("Payment %s REJECTED before submission (%s): %s", payment.id, reason, detail)
        paymentLimits.release(updated)
        if (tellOwner) notifyPaymentFailed(updated, reason)
        return updated.status
    }

    /**
     * Not an activity: for a payment whose run failed at [step]. Rejects it if it is VALIDATED and carries no
     * dispatch claim, and answers whether it did. Throws if the payment is claimed or changed in the meantime.
     *
     * A rejection a control had already decided keeps its reason and, as in the run, tells the customer nothing.
     * If it is unclear whether one objected, the customer is told nothing either: that is for staff to decide.
     */
    open suspend fun rejectNeverSent(paymentId: UUID, step: FailedStep): Boolean {
        val payment = paymentRepository.findById(paymentId)
        if (payment?.status != DomesticPaymentStatus.VALIDATED || payment.schemeDispatchedAt != null) return false
        when (step) {
            FailedStep.NoObjection -> rejectUnsent(payment, DomesticRejectReason.TECHNICAL_ERROR, NOT_FINISHED)
            is FailedStep.FraudRejection -> {
                rejectUnsent(payment, DomesticRejectReason.FRAUD_SUSPECTED, detail = null, tellOwner = false)
                fraudEnforcementMetrics.recordRejection(step.cause)
            }
            FailedStep.SanctionsRejection ->
                rejectUnsent(payment, DomesticRejectReason.SANCTIONS_HIT, detail = null, tellOwner = false)
            is FailedStep.Unclear ->
                rejectUnsent(payment, DomesticRejectReason.TECHNICAL_ERROR, NOT_FINISHED, tellOwner = false)
        }
        return true
    }

    /**
     * The scheme already accepted the payment, and transaction-service then refused the credit.
     * Retrying cannot book it. The payment is REJECTED with AC04; scheme reconciliation stays
     * an operator action, the same residual as an unresolved payee found only at settlement.
     */
    private suspend fun rejectUncreditablePayee(payment: DomesticPayment): DomesticPaymentStatus {
        val reason = DomesticRejectReason.BENEFICIARY_ACCOUNT_CLOSED
        val updated = payment.transitionTo(
            DomesticPaymentStatus.REJECTED,
            reason,
            "booking refused: TARGET_ACCOUNT_NOT_CREDITABLE",
            clock = clock,
        )
        paymentRepository.update(
            updated,
            OutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
            ),
        )
        log.errorf("Payment %s REJECTED at settlement: the payee cannot be credited", payment.id)
        notifyPaymentFailed(updated, reason)
        return updated.status
    }

    /**
     * Book the funds for a payment the scheme has accepted (ADR-0108).
     *
     * This activity FAILS on a settlement fault instead of returning a status (#4182). Returning
     * `SENT_TO_CLEARING` here made the activity a success, and a successful activity is one
     * Temporal never retries — so the workflow completed on a non-terminal business state and the
     * payment was stranded with no timer, no retry and no reader. The configured retry policy
     * existed the whole time; nothing could ever reach it.
     *
     * Retrying is safe, and that is established from the code rather than assumed:
     *  - [SettlementAdapter][com.openbank.domestic.infrastructure.client.SettlementAdapter] sends
     *    `idempotencyKey = "domestic-settlement-<paymentId>"` — payment-scoped and stable across
     *    attempts (no timestamp, no nonce), so every retry carries the key of the first attempt.
     *  - transaction-service deduplicates on that key by early-returning the existing
     *    transaction, which it answers as **201 with that transaction** — measured, not assumed:
     *    `TransactionResource` calls `Response.created(...)` unconditionally, and the only 409s in
     *    that service come from optimistic-lock and state-transition mappers. The adapter maps that
     *    arm to `SettlementOutcome(settled = true)`, so an already-booked payment is a success.
     *    (`SettlementAdapter`'s `HTTP_CONFLICT` branch is unreachable today and kept as defence.)
     *  - the `SENT_TO_CLEARING` guard above makes the activity re-entrant: once the status write
     *    lands, a retry (or an operator re-drive) returns `SETTLED` without calling the port again.
     *
     * So the failure direction is the dangerous one here, not the retry direction: a retry costs at
     * worst a redundant round-trip that returns the same transaction, whereas swallowing costs a
     * customer a payment that left and never arrived.
     */
    override fun settlePayment(paymentId: UUID): DomesticPaymentStatus = vtx {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during settlePayment activity")
        if (payment.status != DomesticPaymentStatus.SENT_TO_CLEARING) return@vtx payment.status
        val outcome = try {
            settlementPort.settle(payment)
        } catch (ex: SettlementRefusedException) {
            log.errorf(ex, "Payment %s cannot be credited; rejecting instead of retrying", paymentId)
            return@vtx rejectUncreditablePayee(payment)
        } catch (ex: SettlementUnavailableException) {
            // Rethrown, not absorbed: this is the planned-degradation case, and failing the
            // activity is what arms the workflow's retry policy. ERROR rather than WARN because a
            // payment that reaches here has left the bank and has not been booked.
            log.errorf(
                ex,
                "Settlement unavailable for payment %s — failing the activity so Temporal retries; " +
                    "the payment stays in SENT_TO_CLEARING and the workflow stays running (#4182)",
                paymentId,
            )
            throw ex
        }
        // Deliberately outside the catch, and with no blanket `catch (Exception)` anywhere in this
        // method. Any other fault — an invalid transition, a repository failure, an adapter bug —
        // propagates with its own type, so Temporal records what actually broke instead of
        // recording the same terminal-looking success the outage produced.
        val transactionId = outcome.transactionId
        if (!outcome.settled || transactionId == null) {
            throw SettlementUnavailableException("Settlement has no proven transaction identity")
        }
        val updated = payment.transitionTo(DomesticPaymentStatus.SETTLED, clock = clock)
        bookingWrites.completeBooking(
            payment = updated,
            transactionId = transactionId,
            outbox = OutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
            ),
        )
        DomesticPaymentStatus.SETTLED
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun openCaseQuietly(
        payment: DomesticPayment,
        riskLevel: AmlCaseSeverity,
        alertCode: String,
        detail: String?,
        matchedEntity: String?,
        caseScope: String = "",
    ) {
        try {
            amlCasePort.openCase(
                OpenAmlCaseCommand(
                    idempotencyKey = "aml-${payment.id}-$alertCode$caseScope",
                    paymentId = payment.id,
                    debtorAccountId = payment.debtorAccountId,
                    customerReference =
                    "${payment.debtorName} / ${payment.debtorAccountNumber}/${payment.debtorBankCode}",
                    riskLevel = riskLevel,
                    alertCode = alertCode,
                    alertDetail = detail,
                    matchedEntity = matchedEntity,
                ),
            )
        } catch (ex: Exception) {
            log.errorf(ex, "Failed to open AML case (%s) for payment %s", alertCode, payment.id)
        }
    }
}

// The helpers below are top-level and live AFTER the class on purpose. They are only used by
// submitScheme, and keeping them out of the class holds DomesticPaymentActivitiesImpl under
// detekt's TooManyFunctions threshold — which fires AT the limit, not above it. Placing them after
// the class also avoids the trap where a top-level declaration sitting between an annotation and
// its intended class silently steals that annotation.

/**
 * True only when the payee of an in-house payment definitely does not exist: account-service said so, or the
 * coordinates denote no issuable account (#19345).
 *
 * No answer is never "does not exist". It is not a failure of the activity either: submitScheme gets three
 * attempts within about six seconds and nothing re-drives a VALIDATED payment, so failing here would strand
 * the payment on a short outage. It goes on instead, and settlement, which retries for seven days, books
 * nothing until the payee is known. The time limit keeps a hung lookup inside the same rule.
 */
private enum class InHousePayeeRefusal { NONE, MISSING, NOT_CREDITABLE }

/**
 * One lookup decides both refusals that must happen before an in-house payment is submitted.
 * No answer is never a refusal (#19345, #19363).
 */
private suspend fun AccountLookupPort.inHousePayeeRefusal(payment: DomesticPayment): InHousePayeeRefusal {
    if (!payment.transferScope.isInHouse) return InHousePayeeRefusal.NONE
    val iban = CzechDomesticIban.canonical(payment.creditorAccountNumber, payment.creditorBankCode)
        ?: return InHousePayeeRefusal.MISSING
    return when (val lookup = withTimeoutOrNull(PAYEE_LOOKUP_TIMEOUT_MS) { findAccountIdByIban(iban) }) {
        AccountIdLookup.NotFound -> InHousePayeeRefusal.MISSING
        is AccountIdLookup.Found ->
            if (lookup.mayCredit == false) InHousePayeeRefusal.NOT_CREDITABLE else InHousePayeeRefusal.NONE
        else -> InHousePayeeRefusal.NONE
    }
}

/** Map the scheme's `pacs.002` reason code to the rail's reject reason (ADR-0104 D4). */
/** #16772: a verdict reached locally must not claim the scheme said it. */
private fun rejectDetailFor(outcome: SchemeSubmissionOutcome): String = if (outcome.transmitted) {
    "scheme reject: ${outcome.reasonCode}"
} else {
    "rejected before transmission: ${outcome.reasonCode}"
}

private fun rejectReasonFor(reasonCode: String?): DomesticRejectReason = when (reasonCode) {
    "AC01" -> DomesticRejectReason.INVALID_ACCOUNT_NUMBER
    "AC04", "AC06" -> DomesticRejectReason.BENEFICIARY_ACCOUNT_CLOSED
    "RC01" -> DomesticRejectReason.INVALID_BANK_CODE
    "AM05" -> DomesticRejectReason.INSUFFICIENT_FUNDS
    // Regulatory reason, as on the SEPA rail: no notice, and the customer channel shows DECLINED without detail.
    "RR04" -> DomesticRejectReason.AML_HOLD
    else -> DomesticRejectReason.TECHNICAL_ERROR
}

/**
 * A dispatch whose outcome could not be established (#4218). The marker stays set, so the rail
 * refuses to submit this payment again and an operator has to reconcile it against the scheme's own
 * record. ERROR, not WARN: unlike an unreachable gateway, this one needs a human.
 */
private fun Logger.ambiguousDispatch(paymentId: UUID, ex: Throwable) = errorf(
    ex,
    "Scheme submission for payment %s failed without a usable verdict — the scheme may hold a " +
        "clearing item for it. Holding in VALIDATED and NOT re-submitting (#4218); reconcile " +
        "against the scheme before releasing this payment.",
    paymentId,
)

internal const val AWAITS_ADMISSION_FAILURE = "PaymentAwaitsAdmission"

/** ADR-0374: a step outside the chain neither admits nor rejects such a payment. Repeating cannot change that. */
private fun refuseAwaitingAdmission(payment: DomesticPayment) {
    if (!payment.awaitsAdmission) return
    throw ApplicationFailure.newNonRetryableFailure(
        "Payment ${payment.id} (${payment.status}) is decided only by the admission chain",
        AWAITS_ADMISSION_FAILURE,
    )
}
