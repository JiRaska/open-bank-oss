// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.domestic.application.port.out

import com.openbank.domestic.domain.model.CustomerFacingRejectReason
import com.openbank.domestic.domain.model.DomesticRejectReason
import java.math.BigDecimal
import java.util.UUID

/**
 * Telling a customer that money they asked to send did not go (#8432).
 *
 * notification-service has declared `TRANSACTION_FAILED` since it was written — rendered, given
 * required variables `amount`/`currency`/`reason` — and **nothing ever emitted it**. It is also the
 * only template in the whole set that covers a payment not happening: there is no SEPA- or
 * domestic-specific rejection template. Neither customer-edge nor the app exposes `rejectReason`
 * either, so today a rejected payment is silent everywhere — the money simply stays put.
 *
 * Deliberately narrow: this carries the SCHEME rejection only. See
 * [customerSafeReason] for what may be said, and the reject-activity in
 * `DomesticPaymentActivitiesImpl` for the path that deliberately stays silent.
 */
interface CustomerNotificationPort {

    /**
     * [partyId] is the account OWNER, resolved from the debtor account — not the actor who
     * submitted the payment. For a delegated payment those differ, and it is the owner whose money
     * did not move.
     *
     * [reason] must already be customer-safe; pass the output of [customerSafeReason].
     *
     * Returns once the request is handed over, and fails otherwise. A repeated call for the same
     * [paymentId] does not notify twice. The deduplication key is the payment id alone, so a second kind of
     * notice about a payment needs a key of its own, or it would be dropped as a repeat of this one.
     */
    suspend fun notifyPaymentFailed(
        paymentId: UUID,
        partyId: UUID,
        amount: BigDecimal,
        currency: String,
        reason: String,
    )
}

/**
 * The closed reason mapping, and the one control in this slice that matters.
 *
 * [DomesticRejectReason] mixes reasons a customer should simply be told — a closed beneficiary
 * account, a wrong bank code, insufficient funds — with three that name a financial-crime control
 * applied to them: [DomesticRejectReason.SANCTIONS_HIT], [DomesticRejectReason.AML_HOLD] and
 * [DomesticRejectReason.FRAUD_SUSPECTED]. Disclosing those is tipping-off, and the enum constant
 * name would go straight onto a lock screen.
 *
 * What is withheld is decided in one place, [DomesticRejectReason.customerFacing], which the payment
 * read uses too, so the notice cannot say more than the read. Both mappings are a closed `when`
 * with no `else`: adding a reason forces a customer-facing decision at compile time. The three sensitive reasons
 * map to a neutral sentence that names no control — and, belt and braces, [mayTellOwner] keeps a
 * payment rejected for one of them from being announced at all.
 */
fun customerSafeReason(reason: DomesticRejectReason?): String = when (reason?.customerFacing) {
    CustomerFacingRejectReason.INSUFFICIENT_FUNDS -> "there was not enough money in the account"
    CustomerFacingRejectReason.BENEFICIARY_ACCOUNT_CLOSED -> "the recipient's account is closed"
    CustomerFacingRejectReason.INVALID_ACCOUNT_NUMBER -> "an account number in the payment was not accepted"
    CustomerFacingRejectReason.INVALID_BANK_CODE -> "the recipient's bank code was not accepted"
    CustomerFacingRejectReason.AMOUNT_LIMIT_EXCEEDED -> "the amount is above the limit for this payment"
    CustomerFacingRejectReason.TECHNICAL_ERROR -> "of a technical problem"
    CustomerFacingRejectReason.DECLINED, null -> "we could not complete it"
}

/**
 * Whether the owner is told of a rejection for [reason] at all. Not for a financial-crime decision: staff may have
 * rejected the payment while it waited, or the scheme may have answered a regulatory code, and a notice of any
 * wording could then tell the customer about the control. Closed, without `else`, like [customerSafeReason].
 */
fun mayTellOwner(reason: DomesticRejectReason?): Boolean = when (reason) {
    DomesticRejectReason.SANCTIONS_HIT,
    DomesticRejectReason.AML_HOLD,
    DomesticRejectReason.FRAUD_SUSPECTED,
    // Stands in for those three on a customer channel.
    DomesticRejectReason.DECLINED,
    -> false
    DomesticRejectReason.INVALID_ACCOUNT_NUMBER,
    DomesticRejectReason.INVALID_BANK_CODE,
    DomesticRejectReason.BENEFICIARY_ACCOUNT_CLOSED,
    DomesticRejectReason.INSUFFICIENT_FUNDS,
    DomesticRejectReason.AMOUNT_LIMIT_EXCEEDED,
    DomesticRejectReason.DEBTOR_ACCOUNT_BLOCKED,
    DomesticRejectReason.TECHNICAL_ERROR,
    null,
    -> true
}
