// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.domain.model

import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * What the third party asked the PSU to pay, validated and frozen: the PSU approves exactly this, and
 * exactly this goes to the payment rail.
 */
data class PaymentInstruction(
    val debtorIban: String,
    val creditorIban: String,
    val creditorName: String,
    val amount: BigDecimal,
    val currency: String,
    val endToEndId: String? = null,
    val remittance: String? = null,
    val variableSymbol: String? = null,
    val specificSymbol: String? = null,
    val constantSymbol: String? = null,
) {
    /** Every field with its length in front, so two different instructions never read the same. */
    fun sha256(): String {
        val canonical = listOf(
            debtorIban, creditorIban, creditorName, amount.toPlainString(), currency,
            endToEndId, remittance, variableSymbol, specificSymbol, constantSymbol,
        ).joinToString("") { if (it == null) "-;" else "${it.length}:$it;" }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

/** The PSU's side of the payment, resolved by the bank and never taken from the third party. */
data class Payer(val accountId: UUID, val partyId: String, val name: String)

enum class InitiationState {
    AWAITING_PSU,

    /** The PSU approved. Whether the rail has the payment is unknown until it answers. */
    APPROVED,
    SUBMITTED,

    /** Refused by the PSU, not approved in time, or refused by the rail. No money moved. */
    REJECTED,
}

data class Initiation(
    val id: UUID,
    val tppId: String,
    val product: PaymentProduct,
    val requestId: String,
    val instruction: PaymentInstruction,
    val payer: Payer,
    val state: InitiationState = InitiationState.AWAITING_PSU,
    val challengeId: UUID? = null,
    val railPaymentId: UUID? = null,
    /** The consent the third party named, if any. */
    val consentId: String? = null,
    /** When the order was last sent to the payment service; null while it never was. */
    val sentAt: Instant? = null,
    /** When the PSU's approval was recorded. Retries do not move it. */
    val approvedAt: Instant? = null,
)
