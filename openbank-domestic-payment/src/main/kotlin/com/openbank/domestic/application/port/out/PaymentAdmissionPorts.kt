// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.HoldDecision
import com.openbank.domestic.domain.model.RecordedFraudScore
import com.openbank.libs.fincrime.admission.AdmissionDecision
import com.openbank.libs.fincrime.admission.AdmissionStep
import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.libs.persistence.outbox.OutboxMessage
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What account-service says about the debtor account, or that it could not be asked (ADR-0374 D4). */
sealed interface AccountStandingLookup {
    /** [reason] is account-service's `StandingReason`, null exactly when the account is in good standing. */
    data class Known(val ownerPartyId: UUID, val mayDebit: Boolean, val reason: String?) : AccountStandingLookup

    /** account-service looked and holds no such account. Accounts are never deleted, so waiting changes nothing. */
    data object NoSuchAccount : AccountStandingLookup

    /**
     * No usable answer. A response without `standing`, or about another account, is
     * [UnavailableCause.MISSING_DATA]: it does not say the account may be debited.
     */
    data class Unavailable(val cause: UnavailableCause) : AccountStandingLookup
}

/** Reads standing WITH the account, in the one lookup the rail already makes (ADR-0374 D4). */
interface AccountStandingPort {
    suspend fun debtorStanding(accountId: UUID): AccountStandingLookup
}

/** Returns the available balance in [currency], or null if no usable answer was obtained. */
interface AccountBalancePort {
    suspend fun availableBalance(accountId: UUID, currency: String): BigDecimal?
}

/**
 * The admission chain's own lifecycle writes. Separate from [DomesticPaymentRepository] because a
 * hold is two facts that must commit together: the status change and the `PAYMENT_HELD` event that
 * opens its case (ADR-0374 D3, D13). Internal, never an operator API.
 */
interface PaymentAdmissionWrites {
    /** The status change and every event it produces, in ONE transaction. */
    suspend fun transition(payment: DomesticPayment, events: List<OutboxMessage>): DomesticPayment

    /**
     * Request the case of a payment that is still HELD: write [event], mark the case as requested
     * at [requestedAt] and record the [reasons] it is asked to decide, in one transaction. A payment
     * whose case was already requested is left as it is, so a repeat writes no second event.
     * Returns false, and writes nothing, when the payment has left HELD in the meantime.
     */
    suspend fun requestCaseWhileHeld(
        paymentId: UUID,
        event: OutboxMessage,
        requestedAt: Instant,
        reasons: Set<String>,
    ): Boolean

    /**
     * Ask for another review of a hold whose review [fromReview] was decided: in one transaction
     * the review number goes up by one, the decision of the earlier review is cleared from the row
     * (its case keeps it), [reasons] become what the new case is asked to decide, and [event]
     * requests that case. Nothing about the hold's start or expiry changes. Returns false, and
     * writes nothing, when the payment is no longer HELD on review [fromReview]: another attempt
     * already asked.
     */
    suspend fun requestNextReview(paymentId: UUID, fromReview: Int, reasons: Set<String>, event: OutboxMessage): Boolean

    /**
     * Accept [decision], made by the case with the key [caseKey], as the decision of the payment's
     * hold, once. It is accepted only for a payment that is HELD with its case requested, when
     * [caseKey] is EXACTLY the key of the hold's current review ([caseKeyOfReview] of the review
     * number on the row; the key is never parsed, so no second spelling of it can match), that has
     * no decision yet, and whose hold has not reached [expiresAfter] since it began: expiry wins
     * over a decision that comes later.
     * The answer says which of those it was; nothing else about the payment changes.
     */
    suspend fun recordHoldDecision(
        paymentId: UUID,
        caseKey: String,
        caseKeyOfReview: (Int) -> String,
        decision: HoldDecision,
        at: Instant,
        expiresAfter: Duration,
    ): HoldDecisionRecord

    /**
     * Keep the first fraud score obtained for the payment. A payment that already has one keeps
     * it; the score does not change the payment's revision or its status.
     */
    suspend fun rememberFraudScore(paymentId: UUID, score: RecordedFraudScore)
}

/** What became of a case decision offered to a hold. One value per outcome, never a boolean. */
enum class HoldDecisionRecord {
    /** Accepted now; the run that reaches the payment applies it. */
    ACCEPTED,

    /** The hold already has a decision; the first one stands. */
    ALREADY_DECIDED,

    /** The deciding case is not the case of the hold's current review; it decides nothing. */
    OTHER_CASE,

    /** The hold has reached its expiry; it ends in rejection whatever the case says now. */
    EXPIRED,

    /** The payment is not HELD with a requested case: there is no hold to decide. */
    NO_HOLD,
}

/** Admission outcomes as enums, one series per value, never a pass/fail boolean. */
interface PaymentAdmissionMetricsPort {
    fun recordDecision(decision: AdmissionDecision)

    /** A control could not answer; counted per step so an outage names its dependency. */
    fun recordUnavailable(step: AdmissionStep, cause: UnavailableCause)

    fun recordHoldEnd(end: PaymentHoldEnd)

    /** A case decision reached the rail; [delivered] is false when no run was open for it. */
    fun recordResolution(release: Boolean, delivered: Boolean)

    /** A hold decision refused because its event did not prove the hold intake opened the case. */
    fun recordUnprovenHoldDecision()
}

/** How a hold ended. */
enum class PaymentHoldEnd {
    /** A re-evaluation found every control answering and admitting. */
    CLEARED_BY_REEVALUATION,
    RELEASED,

    /**
     * Released by the case, and a control the case was opened for no longer applies (its
     * enforcement was switched off during the hold). An operator-controlled release: the evidence
     * that control raised was never decided on.
     */
    RELEASED_CONTROL_NOT_APPLICABLE,

    /** Released by the case, refused by the standing re-run at release (ADR-0374 D13, funds). */
    RELEASE_REFUSED,
    REVIEW_REJECTED,
    EXPIRED,

    /** A re-evaluation found a control that now refuses. */
    REJECTED_BY_REEVALUATION,
}
