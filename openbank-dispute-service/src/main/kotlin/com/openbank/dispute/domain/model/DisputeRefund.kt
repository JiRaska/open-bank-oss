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

    /** transaction-service found the request wrong, [DisputeRefund.reason] says how. It may not be paid. */
    REFUSED,

    /** Owed, but it cannot be booked, for example because the account is closed: a person must pay it. */
    MANUAL_DUE,
    PAID_MANUALLY,

    /** The claim was rejected or withdrawn. */
    NOT_DUE,
    ;

    val isOpen: Boolean get() = this in OPEN

    companion object {
        /** The customer has not been given the money yet. */
        val OPEN: Set<RefundStatus> = setOf(UNDECIDED, AWAITING_APPROVAL, REQUESTED, REFUSED, MANUAL_DUE)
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
) {
    /**
     * The refund after the dispute's status is set to [status] without a remediation outcome.
     * Throws [IllegalStateException] when that change is not allowed any more: once the refund was
     * requested, money may already be moving, and only its outcome may change it.
     */
    fun onStatus(status: DisputeStatus): DisputeRefund {
        val allowedFrom = when (status) {
            DisputeStatus.WITHDRAWN -> setOf(RefundStatus.UNDECIDED)
            DisputeStatus.RESOLVED_MERCHANT ->
                setOf(RefundStatus.UNDECIDED, RefundStatus.AWAITING_APPROVAL, RefundStatus.REFUSED)
            // Accepting the claim needs an amount and a named decision: that is `resolve`.
            DisputeStatus.RESOLVED_CUSTOMER -> emptySet()
            else -> setOf(RefundStatus.UNDECIDED, RefundStatus.AWAITING_APPROVAL, RefundStatus.NOT_DUE)
        }
        check(this.status in allowedFrom) { "A dispute whose refund is ${this.status} cannot become $status" }
        val over = status == DisputeStatus.WITHDRAWN || status == DisputeStatus.RESOLVED_MERCHANT
        // The earlier decision is void, so the person who made it must decide again.
        return DisputeRefund(status = if (over) RefundStatus.NOT_DUE else RefundStatus.UNDECIDED, dueDate = dueDate)
    }

    fun isOverdue(today: LocalDate): Boolean = status.isOpen && today.isAfter(dueDate)

    companion object {
        private val CALENDAR = BusinessCalendar.forCurrency("CZK")

        /** The clock starts when the customer reports the payment, not when the claim is decided. */
        fun reportedOn(day: LocalDate): DisputeRefund = DisputeRefund(dueDate = CALENDAR.addBusinessDays(day, 1))
    }
}

/** What transaction-service reported about a requested refund. */
data class RefundOutcome(
    val disputeId: UUID,
    /** [RefundStatus.POSTED], [RefundStatus.REFUSED] or [RefundStatus.MANUAL_DUE]. */
    val status: RefundStatus,
    val refundTransactionId: UUID?,
    val reason: String?,
)
