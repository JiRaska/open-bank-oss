// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import com.openbank.libs.domain.account.Iban
import com.openbank.psd2.domain.model.DomesticCzPayment
import com.openbank.psd2.domain.model.ObAccountRef
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.PaymentInitiation
import com.openbank.psd2.domain.model.PaymentInstruction
import com.openbank.psd2.domain.model.PaymentProduct
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate

/** Turns a third party's request into the instruction that is frozen, or refuses it before anything is stored. */
internal object PaymentInstructions {
    private const val MINOR_UNITS = 2

    /** What the payment rails store (NUMERIC(20, 6)); sca-service signs up to 18. */
    private const val MAX_INTEGER_DIGITS = 14
    private const val MAX_NAME = 70
    private const val MAX_REMITTANCE = 140
    private const val MAX_END_TO_END = 35

    fun of(product: PaymentProduct, body: Any, clock: Clock): PaymentInstruction {
        val instruction = when (product) {
            PaymentProduct.SEPA_CREDIT_TRANSFERS, PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS -> sepa(body, clock)
            PaymentProduct.DOMESTIC_CZ -> domestic(body, clock)
            // A SIPO request carries no amount, and no payment service here accepts one.
            PaymentProduct.SIPO -> throw InvalidPaymentProductException("SIPO payments are not supported")
        }
        if (instruction.debtorIban == instruction.creditorIban) refuse("Both accounts are the same")
        return instruction
    }

    private fun sepa(body: Any, clock: Clock): PaymentInstruction {
        val payment = body as PaymentInitiation
        refuseAgent(payment.creditorAgent)
        requireToday(payment.requestedExecutionDate, clock)
        if (currency(payment.instructedAmount) != "EUR") refuse("SEPA payments require EUR")
        return PaymentInstruction(
            debtorIban = iban(payment.debtorAccount, "debtorAccount"),
            creditorIban = iban(payment.creditorAccount, "creditorAccount"),
            creditorName = name(payment.creditorName),
            amount = amount(payment.instructedAmount),
            currency = "EUR",
            endToEndId = text(payment.endToEndIdentification, "endToEndIdentification", MAX_END_TO_END),
            remittance = remittance(payment.remittanceInformationUnstructured),
        )
    }

    private fun domestic(body: Any, clock: Clock): PaymentInstruction {
        // Non-HTTP callers must meet the same currency and symbol rules as the endpoints.
        val payment = withNormalisedPaymentSymbols(DomesticCzCurrency.normalize(body as DomesticCzPayment))
            as DomesticCzPayment
        refuseAgent(payment.creditorAgent)
        requireToday(payment.requestedExecutionDate, clock)
        val creditor = iban(payment.creditorAccount, "creditorAccount")
        if (!creditor.startsWith("CZ")) refuse("domestic-cz requires a Czech creditor account")
        return PaymentInstruction(
            debtorIban = iban(payment.debtorAccount, "debtorAccount"),
            creditorIban = creditor,
            creditorName = name(payment.creditorName),
            amount = amount(payment.instructedAmount),
            currency = "CZK",
            endToEndId = text(payment.endToEndIdentification, "endToEndIdentification", MAX_END_TO_END),
            remittance = remittance(payment.remittanceInformationUnstructured),
            variableSymbol = payment.variableSymbol,
            specificSymbol = payment.specificSymbol,
            constantSymbol = payment.constantSymbol,
        )
    }

    private fun iban(ref: ObAccountRef, field: String): String {
        val iban = ref.iban?.filterNot(Char::isWhitespace)?.uppercase()
        if (iban == null || !Iban.isValid(iban)) refuse("$field needs a valid IBAN")
        return iban
    }

    private fun currency(amount: ObAmount) = amount.currency.trim().uppercase()

    /** The amount of a payment or of a question about funds, or a refusal. */
    fun amount(amount: ObAmount): BigDecimal {
        val value = amount.amount
        // Before any arithmetic: a short exponent can name a number of any length.
        if (value.precision().toLong() - value.scale() > MAX_INTEGER_DIGITS) refuse("The amount is too large")
        if (value.signum() <= 0 || value.stripTrailingZeros().scale() > MINOR_UNITS) {
            refuse("The amount must be positive with at most two decimal places")
        }
        return value.setScale(MINOR_UNITS)
    }

    private fun name(value: String) = text(value, "creditorName", MAX_NAME) ?: refuse("creditorName is required")

    private fun remittance(value: String?) = text(value, "remittanceInformationUnstructured", MAX_REMITTANCE)

    /** Too long is refused, not cut: the PSU and the payee must see what the third party sent. */
    private fun text(value: String?, field: String, max: Int): String? {
        val text = value?.trim()?.ifEmpty { null } ?: return null
        if (text.length > max) refuse("$field is longer than $max characters")
        if (text.any(Char::isISOControl)) refuse("$field contains control characters")
        return text
    }
}

/** Nothing here waits for a later day, so such a request must not be taken and paid at once. */
private fun requireToday(date: LocalDate?, clock: Clock) {
    if (date != null && date != LocalDate.now(clock)) refuse("Only payments for today are supported")
}

/** Not ignored: the third party would believe that the bank it named is used. */
private fun refuseAgent(creditorAgent: String?) {
    if (creditorAgent != null) refuse("creditorAgent is not supported")
}

private fun refuse(reason: String): Nothing = throw Psd2RequestFormatException(reason)
