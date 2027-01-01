// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.domain.model.ApprovalKind
import com.openbank.delegation.domain.model.SigningAmount
import com.openbank.libs.domain.account.CzechDomesticIban
import com.openbank.libs.domain.money.CurrencyCode
import java.math.BigDecimal
import java.util.UUID

/**
 * A held instruction states its debit account, amount, currency and creditor twice: in the fields
 * people sign, and in the body the rail receives on release. Both must say the same. A rail that is
 * not listed here, or that belongs to another kind, is refused.
 */
internal object HeldRailRequest {
    private const val MAX_AMOUNT_LENGTH = 40

    /** Where a rail's own request keeps what the payload states. */
    private class Form(
        val kind: ApprovalKind,
        val debtor: String,
        val creditor: String,
        val amount: String?,
        val minorUnits: Boolean = false,
    )

    private const val DOMESTIC = "DOMESTIC"
    private val forms = mapOf(
        DOMESTIC to Form(ApprovalKind.PAYMENT, "debtorAccountId", "creditorAccountNumber", "amount"),
        "SEPA" to Form(ApprovalKind.PAYMENT, "debtorAccountId", "creditorIban", "amount"),
        "SEPA_INSTANT" to Form(ApprovalKind.PAYMENT, "debtorAccountId", "creditorIban", "amount"),
        "SWIFT" to
            Form(ApprovalKind.PAYMENT, "orderingCustomerAccountId", "beneficiaryAccount", "amountMinorUnits", true),
        "STANDING_ORDER" to
            Form(ApprovalKind.STANDING_ORDER, "debitAccountId", "creditorIban", "amountMinorUnits", true),
        "SDD_MANDATE" to Form(ApprovalKind.SDD_MANDATE, "accountId", "creditorIdentifier", null),
    )

    fun requireMatches(kind: ApprovalKind, payload: Map<String, Any?>, amount: SigningAmount?) {
        val form = requireNotNull(forms[payload["rail"] as? String]?.takeIf { it.kind == kind }) {
            "payload.rail is not a rail of kind $kind"
        }
        val request = requireNotNull(payload["railRequest"] as? Map<*, *>) { "payload.railRequest must be an object" }
        val debtor = account(payload["debtorAccountId"])
        require(debtor != null && account(request[form.debtor]) == debtor) {
            "rail request debit account must match payload"
        }
        require(sameAmount(form, request, amount)) { "rail request amount must match payload" }
        require(form.amount == null || currency(request) == amount?.currency) {
            "rail request currency must match payload"
        }
        val creditor = compact(payload[if (kind == ApprovalKind.SDD_MANDATE) "creditorIdentifier" else "creditorIban"])
        require(creditor != null && creditorOf(form, request) == creditor) {
            "rail request creditor must match payload"
        }
        require(kind != ApprovalKind.SDD_MANDATE || request["umr"] == payload["mandateReference"]) {
            "rail request mandate reference must match payload"
        }
    }

    /** A direct debit mandate has no amount on its rail, so a held one may not state an amount either. */
    private fun sameAmount(form: Form, request: Map<*, *>, amount: SigningAmount?): Boolean {
        if (form.amount == null || amount == null) return form.amount == null && amount == null
        val text = request[form.amount]?.toString()?.takeIf { it.length <= MAX_AMOUNT_LENGTH }
        val stated = if (form.minorUnits) {
            text?.toLongOrNull()?.let { BigDecimal.valueOf(it, CurrencyCode.of(amount.currency).defaultFractionDigits) }
        } else {
            text?.toBigDecimalOrNull()
        }
        return stated?.compareTo(amount.amount) == 0
    }

    private fun creditorOf(form: Form, request: Map<*, *>): String? {
        val stated = request[form.creditor] as? String
        if (form !== forms[DOMESTIC]) return compact(stated)
        val bank = request["creditorBankCode"] as? String
        return if (stated == null || bank == null) null else CzechDomesticIban.fromAccountNumber(stated, bank)
    }

    private fun currency(request: Map<*, *>) = (request["currency"] as? String)?.trim()?.uppercase()

    private fun account(value: Any?): UUID? =
        (value as? String)?.let { text -> runCatching { UUID.fromString(text) }.getOrNull() }

    private fun compact(value: Any?): String? =
        (value as? String)?.filterNot { it.isWhitespace() }?.uppercase()?.takeIf { it.isNotEmpty() }
}
