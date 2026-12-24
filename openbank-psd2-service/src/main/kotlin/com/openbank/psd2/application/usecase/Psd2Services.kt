// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.libs.domain.account.CzechPaymentSymbol
import com.openbank.psd2.application.port.`in`.GetPaymentStatusQuery
import com.openbank.psd2.application.port.`in`.InitiatePaymentCommand
import com.openbank.psd2.application.port.`in`.PaymentInitiationUseCase
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.TransactionServiceClient
import com.openbank.psd2.domain.model.DomesticCzPayment
import com.openbank.psd2.domain.model.ObLinks
import com.openbank.psd2.domain.model.PaymentInitiation
import com.openbank.psd2.domain.model.PaymentInitiationResponse
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import com.openbank.psd2.domain.model.SipoPayment
import jakarta.enterprise.context.ApplicationScoped

class ConsentNotFoundException(id: String) : RuntimeException("Consent not found: $id")
class ConsentUnauthorizedException(msg: String) : RuntimeException(msg)
class ConsentExpiredException : RuntimeException("The consent has expired")
class AccessExceededException(limit: Int) :
    RuntimeException("More than $limit accesses of this kind in 24 hours")
class PaymentNotFoundException(id: String) : RuntimeException("Payment not found: $id")
class TppNotAuthorizedException(tppId: String) : RuntimeException("TPP not authorized: $tppId")
class InvalidPaymentProductException(msg: String) : RuntimeException(msg)

// Replaces bare IllegalArgumentException (issue #526): a service-local
// ExceptionMapper<IllegalArgumentException> collided non-deterministically with
// openbank-libs-runtime's own mapper for the identical JDK type — both happen to answer 400,
// but the response BODY shapes differ (this service's Berlin Group NextGenPSD2 `tppMessages`
// array vs libs' generic ApiError envelope), so a TPP client could non-deterministically get
// either shape depending on which provider JAX-RS happened to pick.
class Psd2RequestFormatException(msg: String, cause: Throwable? = null) : RuntimeException(msg, cause)

@ApplicationScoped
class PaymentInitiationService(
    private val transactionClient: TransactionServiceClient,
    private val consentClient: ConsentServiceClient,
) : PaymentInitiationUseCase {

    override suspend fun initiatePayment(command: InitiatePaymentCommand): PaymentInitiationResponse {
        // Non-HTTP callers must meet the same scheme rule before consent-dependent work.
        val schemeChecked: Any = if (command.product == PaymentProduct.DOMESTIC_CZ) {
            DomesticCzCurrency.normalize(command.payment as DomesticCzPayment)
        } else {
            command.payment
        }
        // The normalised copy is what consent and the transaction call see (validate once, use that).
        val payment = withNormalisedPaymentSymbols(schemeChecked)
        val valid = consentClient.validateConsent(
            command.consentId,
            command.tppId,
            if (command.product == PaymentProduct.DOMESTIC_CZ) {
                "DOMESTIC_PAYMENT_INITIATE"
            } else if (command.product == PaymentProduct.SIPO) {
                "SIPO_PAYMENT_INITIATE"
            } else {
                "PAYMENTS_INITIATE"
            },
            debtorIban(payment),
        )
        if (!valid) throw ConsentUnauthorizedException("Consent does not allow payment initiation")

        val paymentId = when (command.product) {
            PaymentProduct.SEPA_CREDIT_TRANSFERS,
            PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS,
            -> {
                val p = payment as PaymentInitiation
                transactionClient.initiatePayment(
                    debtorIban = p.debtorAccount.iban ?: throw InvalidPaymentProductException("Debtor IBAN required"),
                    creditorIban = p.creditorAccount.iban
                        ?: throw InvalidPaymentProductException("Creditor IBAN required"),
                    creditorName = p.creditorName,
                    amount = p.instructedAmount.amount,
                    currency = p.instructedAmount.currency,
                    endToEndId = p.endToEndIdentification,
                    remittanceInfo = p.remittanceInformationUnstructured,
                    idempotencyKey = command.idempotencyKey,
                )
            }
            PaymentProduct.DOMESTIC_CZ -> {
                val p = payment as DomesticCzPayment
                transactionClient.initiatePayment(
                    debtorIban = p.debtorAccount.iban ?: throw InvalidPaymentProductException("Debtor IBAN required"),
                    creditorIban = p.creditorAccount.iban
                        ?: throw InvalidPaymentProductException("Creditor IBAN required"),
                    creditorName = p.creditorName,
                    amount = p.instructedAmount.amount,
                    currency = p.instructedAmount.currency,
                    endToEndId = p.endToEndIdentification,
                    remittanceInfo = listOfNotNull(
                        p.variableSymbol,
                        p.specificSymbol,
                        p.constantSymbol,
                    ).joinToString("/"),
                    idempotencyKey = command.idempotencyKey,
                )
            }
            PaymentProduct.SIPO -> {
                val p = payment as SipoPayment
                transactionClient.initiatePayment(
                    debtorIban = p.debtorAccount.iban ?: throw InvalidPaymentProductException("Debtor IBAN required"),
                    creditorIban = "CZ0000000000000000000000",
                    creditorName = "SIPO",
                    amount = java.math.BigDecimal.ZERO,
                    currency = "CZK",
                    endToEndId = p.sipoNumber,
                    remittanceInfo = p.variableSymbol,
                    idempotencyKey = command.idempotencyKey,
                )
            }
        }

        return PaymentInitiationResponse(
            paymentId = paymentId,
            transactionStatus = PaymentStatus.RCVD,
            scaStatus = "received",
            links = ObLinks(
                self = "/open-banking/v2/payments/${command.product.name.lowercase()}/$paymentId",
                status = "/open-banking/v2/payments/${command.product.name.lowercase()}/$paymentId/status",
            ),
        )
    }

    override suspend fun getPaymentStatus(query: GetPaymentStatusQuery): PaymentStatus =
        transactionClient.getPaymentStatus(query.paymentId)

    private fun debtorIban(payment: Any): String? = when (payment) {
        is PaymentInitiation -> payment.debtorAccount.iban
        is DomesticCzPayment -> payment.debtorAccount.iban
        is SipoPayment -> payment.debtorAccount.iban
        else -> null
    }
}

/**
 * VS/SS are 1-10 ASCII digits and KS 1-4 (libs-domain [CzechPaymentSymbol]; KS matches the
 * domestic-payment column). Validated and normalised ONCE, and the normalised copy is what the
 * rest of initiation uses, so the value that passed the check is the value that is forwarded.
 * Blank is "no symbol": TPPs send "" for an unused field, and that was accepted before this check
 * existed. Runs before consent, like the CZK rule, so a malformed symbol is a 400.
 */
internal fun withNormalisedPaymentSymbols(payment: Any): Any = try {
    when (payment) {
        is DomesticCzPayment -> payment.copy(
            variableSymbol = CzechPaymentSymbol.VARIABLE.normalise(payment.variableSymbol),
            specificSymbol = CzechPaymentSymbol.SPECIFIC.normalise(payment.specificSymbol),
            constantSymbol = CzechPaymentSymbol.CONSTANT.normalise(payment.constantSymbol),
        )
        is SipoPayment -> payment.copy(variableSymbol = CzechPaymentSymbol.VARIABLE.normalise(payment.variableSymbol))
        else -> payment
    }
} catch (e: IllegalArgumentException) {
    throw Psd2RequestFormatException(e.message ?: "invalid payment symbol", e)
}
