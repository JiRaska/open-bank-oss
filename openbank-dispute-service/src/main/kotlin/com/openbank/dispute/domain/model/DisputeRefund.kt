// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.domain.model

import com.openbank.libs.domain.calendar.BusinessCalendar
import java.time.LocalDate
import java.util.UUID

enum class RefundStatus {
    /** The clock runs, nobody has decided. */
    UNDECIDED,

    /** One person accepted the claim; a second one must confirm it. */
    AWAITING_APPROVAL,

    /** transaction-service was asked to book the refund. */
    REQUESTED,
    POSTED,

    /**
     * transaction-service found the request wrong, [DisputeRefund.reason] says how, or the claim was
     * accepted before refunds existed. Not paid as it stands: staff correct it or decide otherwise.
     */
    REFUSED,

    /** Owed, but it cannot be booked, for example because the account is closed: a person must pay it. */
    MANUAL_DUE,

    /** One person says it was paid outside; a second one must confirm it. */
    MANUAL_UNCONFIRMED,
    PAID_MANUALLY,

    /** The claim was rejected or withdrawn. */
    NOT_DUE,
    ;

    val isOpen: Boolean get() = this in OPEN

    companion object {
        /** The customer has not been given the money yet. */
        val OPEN: Set<RefundStatus> = setOf(
            UNDECIDED,
            AWAITING_APPROVAL,
            REQUESTED,
            REFUSED,
            MANUAL_DUE,
            MANUAL_UNCONFIRMED,
        )
    }
}

/**
 * The refund the bank owes for an unauthorised payment (Directive 2015/2366 Art. 73). Null on
 * every other dispute.
 */
data class DisputeRefund(
    val status: RefundStatus = RefundStatus.UNDECIDED,
    /** The refund is late once this day is over. */
    val dueDate: LocalDate,
    /** The two authenticated people, never a name taken from a request body. */
    val decidedBy: String? = null,
    val approvedBy: String? = null,
    val refundTransactionId: UUID? = null,
    val reason: String? = null,
    /** Counts the approved requests, so an answer to an earlier one cannot settle a later one. */
    val attempt: Int = 0,
    val manualReference: String? = null,
    val manualRecordedBy: String? = null,
    val manualConfirmedBy: String? = null,
    /** Grows with every decision, correction and recorded payment: names what a second person reviewed. */
    val revision: Int = 0,
    /** Everybody who changed the claim or the refund since the last approval. None of them may approve it. */
    val changedBy: Set<String> = emptySet(),
) {
    fun changed(person: String): DisputeRefund = copy(revision = revision + 1, changedBy = changedBy + person)

    /** The claim is accepted, or accepted again, by [person]; every earlier step is void. */
    fun accepted(person: String): DisputeRefund = DisputeRefund(
        status = RefundStatus.AWAITING_APPROVAL,
        dueDate = dueDate,
        decidedBy = person,
        attempt = attempt,
        revision = revision,
        changedBy = changedBy,
    ).changed(person)

    /**
     * [person] confirms what they saw as [reviewed]. Throws [IllegalStateException] when it changed
     * since, [IllegalArgumentException] when they changed it themselves.
     */
    fun requireReview(reviewed: Int, person: String) {
        check(reviewed == revision) { "The refund changed since revision $reviewed, it is now at $revision" }
        require(person !in changedBy) { "The refund must be confirmed by a different person than changed it" }
    }

    /**
     * The refund after the dispute's status is set to [status] without a remediation outcome.
     * Throws [IllegalStateException] when that change is not allowed any more: once the refund was
     * requested, money may already be moving, and only its outcome may change it.
     */
    fun onStatus(status: DisputeStatus): DisputeRefund {
        val allowedFrom = when (status) {
            DisputeStatus.WITHDRAWN -> setOf(RefundStatus.UNDECIDED)
            DisputeStatus.RESOLVED_MERCHANT -> setOfNotNull(
                RefundStatus.UNDECIDED,
                RefundStatus.AWAITING_APPROVAL,
                RefundStatus.REFUSED,
                // Handed over for a decision, not because the money is known to be owed.
                RefundStatus.MANUAL_DUE.takeIf { reason == OWN_ACCOUNT_TRANSFER },
            )
            // Accepting the claim needs an amount and a named decision: that is `resolve`.
            DisputeStatus.RESOLVED_CUSTOMER -> emptySet()
            else -> setOf(RefundStatus.UNDECIDED, RefundStatus.AWAITING_APPROVAL, RefundStatus.NOT_DUE)
        }
        check(this.status in allowedFrom) { "A dispute whose refund is ${this.status} cannot become $status" }
        val over = status == DisputeStatus.WITHDRAWN || status == DisputeStatus.RESOLVED_MERCHANT
        // The earlier decision is void, so the person who made it must decide again.
        return DisputeRefund(
            status = if (over) RefundStatus.NOT_DUE else RefundStatus.UNDECIDED,
            dueDate = dueDate,
            attempt = attempt,
            revision = revision + 1,
            changedBy = changedBy,
        )
    }

    fun isOverdue(today: LocalDate): Boolean = status.isOpen && today.isAfter(dueDate)

    companion object {
        private val CALENDAR = BusinessCalendar.forCurrency("CZK")

        /** Reason transaction-service gives for a transfer between two accounts of one customer. */
        const val OWN_ACCOUNT_TRANSFER = "OWN_ACCOUNT_TRANSFER"

        /** The claim was accepted before refunds were booked, so nobody was asked to pay it. */
        const val DECIDED_BEFORE_REFUNDS = "DECIDED_BEFORE_REFUNDS"

        /** The clock starts when the customer reports the payment, not when the claim is decided. */
        fun reportedOn(day: LocalDate): DisputeRefund = DisputeRefund(dueDate = CALENDAR.addBusinessDays(day, 1))

        /** The refund of a dispute stored without one: the same clock, and a state somebody must act on. */
        fun ofEarlierDispute(status: DisputeStatus, reportedOn: LocalDate): DisputeRefund {
            val refund = reportedOn(reportedOn)
            return when (status) {
                DisputeStatus.RESOLVED_CUSTOMER ->
                    refund.copy(status = RefundStatus.REFUSED, reason = DECIDED_BEFORE_REFUNDS)
                DisputeStatus.RESOLVED_MERCHANT, DisputeStatus.WITHDRAWN -> refund.copy(status = RefundStatus.NOT_DUE)
                else -> refund
            }
        }
    }
}

/** What transaction-service reported about a requested refund. */
data class RefundOutcome(
    val disputeId: UUID,
    /** The [DisputeRefund.attempt] this answers. */
    val attempt: Int,
    /** [RefundStatus.POSTED], [RefundStatus.REFUSED] or [RefundStatus.MANUAL_DUE]. */
    val status: RefundStatus,
    val refundTransactionId: UUID?,
    val reason: String?,
)
