// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.out

import com.openbank.sepa.domain.model.SepaRejectReason
import java.math.BigDecimal
import java.util.UUID

/** Who owns the debtor account, and so who is told that a payment failed. */
sealed interface AccountOwnerLookup {
    data class Found(val partyId: UUID) : AccountOwnerLookup

    /** account-service holds no such account. Asking again changes nothing. */
    data object NoSuchAccount : AccountOwnerLookup

    data object Unavailable : AccountOwnerLookup
}

interface AccountOwnerPort {
    suspend fun ownerOf(accountId: UUID): AccountOwnerLookup
}

/** Tells a customer that money they asked to send did not go. */
interface CustomerNotificationPort {
    /**
     * Returns once the request is handed over, and fails otherwise. All calls for the same
     * [paymentId] are one notice. [reason] must be the output of [customerSafeReason].
     */
    suspend fun notifyPaymentFailed(
        paymentId: UUID,
        partyId: UUID,
        amount: BigDecimal,
        currency: String,
        reason: String,
    )
}

private const val NEUTRAL_REASON = "we could not complete it"

/** The sentence for the notice. A withheld or missing reason reads as one neutral sentence. */
fun customerSafeReason(reason: SepaRejectReason?): String = reason?.customerText ?: NEUTRAL_REASON
