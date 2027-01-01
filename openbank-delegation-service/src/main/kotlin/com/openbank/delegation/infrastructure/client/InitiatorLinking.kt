// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.openbank.delegation.application.port.out.InitiatorLink
import com.openbank.libs.domain.account.CzechDomesticIban
import java.math.BigDecimal

/** Did the initiator's challenge sign the instruction that is being held? Unknown forms are refused. */
internal object InitiatorLinking {
    private const val APPROVAL_PURPOSE = "APPROVAL"
    private const val PAYEE_NAMESPACE = "payee-verification:"
    private const val MAX_AMOUNT_LENGTH = 30
    private const val MASK = "\u2026"
    private const val MASK_PREFIX = 2
    private const val MASK_TAIL = 4

    /** Plain digits only: an exponent has no place in an amount a person signed. */
    private val PLAIN_AMOUNT = Regex("[0-9]+(\\.[0-9]+)?")

    fun covers(purpose: String?, signed: SignedLinking?, link: InitiatorLink): Boolean {
        if (signed == null) return false
        return sameAmount(signed, link) &&
            sameCreditor(signed.creditorIban, link) &&
            ownNamespace(purpose, signed, link)
    }

    private fun sameAmount(signed: SignedLinking, link: InitiatorLink): Boolean {
        val expected = link.amount ?: return signed.amount == null
        val amount = signed.amount?.takeIf { it.length <= MAX_AMOUNT_LENGTH && PLAIN_AMOUNT.matches(it) }
        return amount != null &&
            BigDecimal(amount).compareTo(expected.amount) == 0 &&
            signed.currency?.trim().equals(expected.currency, ignoreCase = true)
    }

    /**
     * The customer signs the account as they entered it: an IBAN, or a Czech account number with its
     * bank code, which names exactly one IBAN. An SDD mandate signs the creditor identifier.
     *
     * A mask does not name one account. It counts only when customer-edge says that it resolved the
     * account itself from its payment session: there the payer never learns the full number.
     */
    private fun sameCreditor(signed: String?, link: InitiatorLink): Boolean {
        val expected = compact(link.creditor)
        val actual = signed?.let(::compact) ?: return false
        return actual == expected ||
            domesticIban(actual) == expected ||
            (link.creditorFromPaymentSession && actual == masked(expected))
    }

    private fun domesticIban(account: String): String? {
        val parts = account.split('/')
        return if (parts.size == 2) CzechDomesticIban.fromAccountNumber(parts[0], parts[1]) else null
    }

    private fun masked(iban: String) = iban.take(MASK_PREFIX) + MASK + iban.takeLast(MASK_TAIL)

    /**
     * An APPROVAL also signs co-signatures and other requests. Only a verified payee is an initiation
     * that can be held, only on a rail with payee verification, and its id repeats the hash it signs.
     */
    private fun ownNamespace(purpose: String?, signed: SignedLinking, link: InitiatorLink): Boolean {
        val id = signed.approvalRequestId
        if (purpose != APPROVAL_PURPOSE) return id == null
        val hash = signed.payloadSha256 ?: return false
        return link.payeeVerificationRail && id == PAYEE_NAMESPACE + hash
    }

    private fun compact(value: String) = value.filterNot { it.isWhitespace() }.uppercase()
}
