// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.domain.model

import com.openbank.libs.domain.money.Money
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

enum class SepaPaymentStatus {
    RECEIVED,

    /**
     * Parked before the payment was sent (ADR-0374 D3): a control wants a human, or could not answer.
     * It ends only as VALIDATED or REJECTED, never through the operator status endpoint.
     */
    HELD,
    VALIDATED,
    PROCESSING,
    COMPLETED,
    REJECTED,
    RETURNED,
    CANCELLED,
    ;

    /**
     * What a customer or a third party reads. That a payment is held is not theirs to learn (ADR-0374 D13).
     * Exhaustive without `else`, so a new status does not compile until it is decided.
     */
    val customerFacing: SepaPaymentStatus
        get() = when (this) {
            RECEIVED, HELD -> RECEIVED
            VALIDATED, PROCESSING, COMPLETED, REJECTED, RETURNED, CANCELLED -> this
        }
}

enum class SepaPaymentType { SCT, SCT_INST }

enum class SepaRejectReason {
    INSUFFICIENT_FUNDS,
    INVALID_IBAN,

    /** Does not say whose account is closed, so it is withheld. Staff can record it. */
    ACCOUNT_CLOSED,

    /** The payee's account is closed. Only the scheme's answer (AC04) sets it. */
    BENEFICIARY_ACCOUNT_CLOSED,
    ACCOUNT_FROZEN,
    INVALID_BIC,
    AMOUNT_LIMIT_EXCEEDED,
    AML_HOLD,
    SANCTIONS_HIT,

    /** The debtor account may not be debited (ADR-0374 D4). The cause stays in account-service. */
    DEBTOR_ACCOUNT_BLOCKED,
    TECHNICAL_ERROR,

    /** The neutral reason the customer channel is shown for [withheldFromCustomer]. Never set on a payment. */
    DECLINED,
    ;

    /**
     * What the customer may be told, or null for a reason that is withheld. The payment read and the notice
     * both follow from it. Exhaustive without `else`, so a new reason does not compile until it is decided.
     * The readable reasons are the ones customer-edge lists, because the customer can act on them.
     */
    val customerText: String?
        get() = when (this) {
            INSUFFICIENT_FUNDS -> "there was not enough money in the account"
            INVALID_IBAN -> "an account number in the payment was not accepted"
            INVALID_BIC -> "the recipient's bank code was not accepted"
            BENEFICIARY_ACCOUNT_CLOSED -> "the recipient's account is closed"
            AMOUNT_LIMIT_EXCEEDED -> "the amount is above the limit for this payment"
            TECHNICAL_ERROR -> "of a technical problem"
            ACCOUNT_CLOSED, ACCOUNT_FROZEN, AML_HOLD, SANCTIONS_HIT, DEBTOR_ACCOUNT_BLOCKED, DECLINED -> null
        }

    val withheldFromCustomer: Boolean
        get() = customerText == null
}

data class SepaPayment(
    val id: UUID,
    val idempotencyKey: String,
    val type: SepaPaymentType,
    val status: SepaPaymentStatus,
    val debtorAccountId: UUID,
    val debtorIban: String,
    val debtorName: String,
    val creditorIban: String,
    val creditorName: String,
    val creditorBic: String?,
    /** Always a valid kernel [Money]: built at the inbound boundary, never rounded (#11642). */
    val amount: Money,
    val remittanceInfo: String?,
    val endToEndId: String,
    val rejectReason: SepaRejectReason?,
    val rejectDetail: String?,
    val submittedAt: Instant?,
    val completedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** Monotonic aggregate revision persisted with every lifecycle transition. */
    val revision: Long = 0,
    val transactionId: UUID? = null,
    /** Request fingerprint the payment was created under (#10916); `null` for legacy rows. */
    val requestHash: String? = null,
    /** ADR-0400 D7: set when a connected assistant's approved proposal originated this payment. */
    val initiationOrigin: InitiationOrigin? = null,
    /** The account that created the payment and its person. Null when no creator is stored. */
    val initiator: PaymentInitiator? = null,
    val returnIntent: SepaReturnIntent? = null,
    /** When the payment was HELD, kept after the hold ends. Null for a payment that was never held. */
    val heldAt: Instant? = null,
) {
    /** ISO 4217 code of [amount], the spelling every outbound contract carries. */
    val currency: String get() = amount.currency.code

    fun transitionTo(
        targetStatus: SepaPaymentStatus,
        reason: SepaRejectReason? = null,
        detail: String? = null,
        clock: Clock,
    ): SepaPayment {
        val now = Instant.now(clock)
        require(
            targetStatus != SepaPaymentStatus.RETURNED ||
                (returnIntent?.resolvedAt != null && returnIntent.reversalTransactionId != null),
        ) {
            "RETURNED requires a proven reversal intent"
        }
        require(canTransitionTo(targetStatus)) { "Invalid SEPA payment status transition: $status -> $targetStatus" }
        require(targetStatus != SepaPaymentStatus.REJECTED || reason != null) {
            "Reject reason is required for REJECTED status"
        }
        require(reason != SepaRejectReason.DECLINED) { "DECLINED is shown to a customer, never recorded" }

        return copy(
            status = targetStatus,
            rejectReason = if (targetStatus == SepaPaymentStatus.REJECTED) reason else null,
            rejectDetail = if (targetStatus == SepaPaymentStatus.REJECTED) detail else null,
            submittedAt = when (targetStatus) {
                SepaPaymentStatus.VALIDATED,
                SepaPaymentStatus.PROCESSING,
                SepaPaymentStatus.COMPLETED,
                SepaPaymentStatus.REJECTED,
                SepaPaymentStatus.RETURNED,
                SepaPaymentStatus.CANCELLED,
                -> submittedAt ?: now
                SepaPaymentStatus.RECEIVED, SepaPaymentStatus.HELD -> submittedAt
            },
            completedAt = when (targetStatus) {
                SepaPaymentStatus.COMPLETED,
                SepaPaymentStatus.RETURNED,
                SepaPaymentStatus.CANCELLED,
                -> now
                else -> completedAt
            },
            updatedAt = now,
            revision = revision + 1,
            heldAt = if (targetStatus == SepaPaymentStatus.HELD) now else heldAt,
        )
    }

    /** When this hold ends in rejection unless it was released before, [term] after it began. Null when not HELD. */
    fun holdExpiresAt(term: Duration): Instant? = if (status ==
        SepaPaymentStatus.HELD
    ) {
        checkNotNull(heldAt) { "HELD payment $id has no start" }.plus(term)
    } else {
        null
    }

    /** Pending returns retain recovery states; only a known original identity permits completion. */
    private fun unresolvedReturnAllows(targetStatus: SepaPaymentStatus): Boolean {
        val intent = returnIntent ?: return true
        if (intent.resolvedAt != null) return true
        if (targetStatus !in setOf(SepaPaymentStatus.PROCESSING, SepaPaymentStatus.COMPLETED)) return false
        return targetStatus != SepaPaymentStatus.COMPLETED ||
            (transactionId != null && intent.originalTransactionId == transactionId)
    }

    fun canTransitionTo(targetStatus: SepaPaymentStatus): Boolean {
        if (!unresolvedReturnAllows(targetStatus)) return false
        if (targetStatus == SepaPaymentStatus.RETURNED &&
            (returnIntent?.resolvedAt == null || returnIntent.reversalTransactionId == null)
        ) {
            return false
        }
        return when (status) {
            SepaPaymentStatus.RECEIVED -> targetStatus in setOf(
                SepaPaymentStatus.HELD,
                SepaPaymentStatus.VALIDATED,
                SepaPaymentStatus.REJECTED,
                SepaPaymentStatus.CANCELLED,
            )

            // Nothing left the bank yet, so a hold is either admitted or refused.
            SepaPaymentStatus.HELD -> targetStatus in setOf(
                SepaPaymentStatus.VALIDATED,
                SepaPaymentStatus.REJECTED,
            )

            SepaPaymentStatus.VALIDATED -> targetStatus in setOf(
                SepaPaymentStatus.PROCESSING,
                SepaPaymentStatus.REJECTED,
                SepaPaymentStatus.CANCELLED,
            )

            SepaPaymentStatus.PROCESSING -> targetStatus in setOf(
                SepaPaymentStatus.COMPLETED,
                SepaPaymentStatus.RETURNED,
                SepaPaymentStatus.REJECTED,
            )

            // ADR-0111: a settled SCT may return, but only with the proven intent checked above.
            SepaPaymentStatus.COMPLETED -> targetStatus == SepaPaymentStatus.RETURNED

            SepaPaymentStatus.REJECTED,
            SepaPaymentStatus.RETURNED,
            SepaPaymentStatus.CANCELLED,
            -> false
        }
    }
}
