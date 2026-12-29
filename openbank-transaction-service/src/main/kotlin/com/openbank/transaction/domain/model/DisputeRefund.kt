// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.domain.model

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What dispute-service asks for once two people have accepted an unauthorised-payment claim. */
data class DisputeRefundRequest(
    val disputeId: UUID,
    val originalTransactionId: UUID,
    val accountId: UUID,
    /** True for UPHELD (the whole payment), false for PARTIAL. */
    val fullRefund: Boolean,
    val amount: BigDecimal,
    val currencyCode: String,
    /** End of the business day after the customer reported the payment (PSD2 Art. 73(1)). */
    val dueDate: LocalDate,
    val makerId: String?,
    val checkerId: String?,
    /** 1 for the first approval; staff correct a refused claim and approve it again under the next number. */
    val attempt: Int = 1,
) {
    /** A redelivery must ask for the same money; [BigDecimal.equals] would compare the scale too. */
    fun sameFactsAs(other: DisputeRefundRequest): Boolean = amount.compareTo(other.amount) == 0 &&
        copy(amount = BigDecimal.ZERO) == other.copy(amount = BigDecimal.ZERO)
}

enum class DisputeRefundStatus {
    /** Accepted and stored; nothing is booked yet. */
    RECEIVED,

    /** The refund transaction is committed and its payment workflow owns the posting. */
    BOOKING,
    POSTED,

    /** Not owed as requested; holds no claim on the payment. The reason says why. A later attempt may follow. */
    REFUSED,

    /** Owed, but it could not be booked: a person pays it outside. Still blocks any other refund. */
    MANUAL_DUE,
    PAID_MANUALLY,
}

enum class DisputeRefundRefusal {
    FOUR_EYES_MISSING,
    ORIGINAL_NOT_FOUND,
    ORIGINAL_NOT_COMPLETED,
    ORIGINAL_NOT_A_CUSTOMER_PAYMENT,
    ALREADY_REFUNDED,
    ACCOUNT_MISMATCH,
    CURRENCY_MISMATCH,
    AMOUNT_MISMATCH,

    /** A later attempt names another payment, account or deadline than the dispute's first one. */
    REQUEST_CHANGED,
    ACCOUNT_NOT_CREDITABLE,

    /** The ledger refused the posting, or the payment workflow ended without one. Nothing was posted. */
    PAYMENT_FAILED,

    /** Both accounts belong to one customer, who still has the money. A person decides. */
    OWN_ACCOUNT_TRANSFER,

    /** The rollout switch is off, so staff pay the refund. */
    AUTOMATIC_REFUND_OFF,
}

data class DisputeRefund(
    val request: DisputeRefundRequest,
    val status: DisputeRefundStatus,
    val refusal: DisputeRefundRefusal? = null,
    val refundTransactionId: UUID? = null,
)

/**
 * Decides whether a refund request may be booked against [Transaction] it names. Everything in the
 * request came from outside this service, so each fact is compared with the booked payment.
 */
object DisputeRefundPolicy {

    /** [alreadyRefunded]: another dispute's refund, or a reversal, already returned this payment. */
    fun refusal(
        request: DisputeRefundRequest,
        original: Transaction?,
        alreadyRefunded: Boolean,
    ): DisputeRefundRefusal? = when {
        !twoPeopleDecided(request) -> DisputeRefundRefusal.FOUR_EYES_MISSING
        original == null -> DisputeRefundRefusal.ORIGINAL_NOT_FOUND
        alreadyRefunded || original.status == TransactionStatus.REVERSED -> DisputeRefundRefusal.ALREADY_REFUNDED
        original.status != TransactionStatus.COMPLETED -> DisputeRefundRefusal.ORIGINAL_NOT_COMPLETED
        !isCustomerPayment(original) -> DisputeRefundRefusal.ORIGINAL_NOT_A_CUSTOMER_PAYMENT
        original.sourceAccountId != request.accountId -> DisputeRefundRefusal.ACCOUNT_MISMATCH
        // baseAmount is what left the customer's account; it equals amount unless the payment was converted.
        original.baseAmount.currency.code != request.currencyCode -> DisputeRefundRefusal.CURRENCY_MISMATCH
        !amountMatches(request, original.baseAmount.amount) -> DisputeRefundRefusal.AMOUNT_MISMATCH
        else -> null
    }

    private fun twoPeopleDecided(request: DisputeRefundRequest): Boolean =
        !request.makerId.isNullOrBlank() && !request.checkerId.isNullOrBlank() && request.makerId != request.checkerId

    private fun isCustomerPayment(original: Transaction): Boolean = original.sourceAccountId != null &&
        original.recordOnlyProducer == null &&
        original.type in setOf(TransactionType.DEBIT, TransactionType.TRANSFER)

    private fun amountMatches(request: DisputeRefundRequest, debited: BigDecimal): Boolean = if (request.fullRefund) {
        request.amount.compareTo(debited) == 0
    } else {
        request.amount.signum() > 0 &&
            request.amount < debited &&
            // A fraction of the smallest coin cannot be booked, and it is not ours to round.
            request.amount.stripTrailingZeros().scale() <= debited.scale()
    }
}
