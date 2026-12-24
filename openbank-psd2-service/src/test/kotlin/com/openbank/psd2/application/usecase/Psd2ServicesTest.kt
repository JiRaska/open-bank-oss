// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.GetPaymentStatusQuery
import com.openbank.psd2.application.port.`in`.InitiatePaymentCommand
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.TransactionServiceClient
import com.openbank.psd2.domain.model.DomesticCzPayment
import com.openbank.psd2.domain.model.ObAccountRef
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.PaymentInitiation
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import com.openbank.psd2.domain.model.SipoPayment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class Psd2ServicesTest {

    private val consentClient = mockk<ConsentServiceClient>()
    private val transactionClient = mockk<TransactionServiceClient>()

    private val paymentInitiationService = PaymentInitiationService(transactionClient, consentClient)

    @Test
    fun `initiatePayment validates SEPA consent scope and delegates to transactionClient`(): Unit = runBlocking {
        val payment = PaymentInitiation(
            endToEndIdentification = "e2e-1",
            debtorAccount = sampleAccountRef("CZ6508000000192000145399"),
            instructedAmount = ObAmount("CZK", BigDecimal("100.00")),
            creditorAccount = sampleAccountRef("CZ1234567890123456789012"),
            creditorName = "Acme",
            creditorAddress = null,
            remittanceInformationUnstructured = "invoice 123",
            requestedExecutionDate = null,
        )
        val command = InitiatePaymentCommand(
            tppId = "tpp-1",
            consentId = "consent-1",
            product = PaymentProduct.SEPA_CREDIT_TRANSFERS,
            payment = payment,
            idempotencyKey = "idem-1",
        )

        coEvery {
            consentClient.validateConsent("consent-1", "tpp-1", "PAYMENTS_INITIATE", "CZ6508000000192000145399")
        } returns true
        coEvery {
            transactionClient.initiatePayment(
                debtorIban = "CZ6508000000192000145399",
                creditorIban = "CZ1234567890123456789012",
                creditorName = "Acme",
                amount = BigDecimal("100.00"),
                currency = "CZK",
                endToEndId = "e2e-1",
                remittanceInfo = "invoice 123",
                idempotencyKey = "idem-1",
            )
        } returns "payment-1"

        val result = paymentInitiationService.initiatePayment(command)

        assertThat(result.paymentId).isEqualTo("payment-1")
        assertThat(result.transactionStatus).isEqualTo(PaymentStatus.RCVD)
        assertThat(result.scaStatus).isEqualTo("received")
        assertThat(result.links.self).isEqualTo("/open-banking/v2/payments/sepa_credit_transfers/payment-1")
        assertThat(result.links.status).isEqualTo("/open-banking/v2/payments/sepa_credit_transfers/payment-1/status")
    }

    @Test
    fun `initiatePayment throws ConsentUnauthorizedException when consent invalid`(): Unit = runBlocking {
        val payment = PaymentInitiation(
            endToEndIdentification = null,
            debtorAccount = sampleAccountRef("CZ6508000000192000145399"),
            instructedAmount = ObAmount("CZK", BigDecimal("50.00")),
            creditorAccount = sampleAccountRef("CZ1234567890123456789012"),
            creditorName = "Acme",
            creditorAddress = null,
            remittanceInformationUnstructured = null,
            requestedExecutionDate = null,
        )
        val command = InitiatePaymentCommand(
            tppId = "tpp-1",
            consentId = "consent-1",
            product = PaymentProduct.SEPA_CREDIT_TRANSFERS,
            payment = payment,
            idempotencyKey = "idem-2",
        )
        coEvery {
            consentClient.validateConsent("consent-1", "tpp-1", "PAYMENTS_INITIATE", "CZ6508000000192000145399")
        } returns false

        assertThatThrownBy { runBlocking { paymentInitiationService.initiatePayment(command) } }
            .isInstanceOf(ConsentUnauthorizedException::class.java)
    }

    @Test
    fun `initiatePayment requires debtor IBAN for SEPA payment`(): Unit = runBlocking {
        val payment = PaymentInitiation(
            endToEndIdentification = null,
            debtorAccount = sampleAccountRef(null),
            instructedAmount = ObAmount("CZK", BigDecimal("50.00")),
            creditorAccount = sampleAccountRef("CZ1234567890123456789012"),
            creditorName = "Acme",
            creditorAddress = null,
            remittanceInformationUnstructured = null,
            requestedExecutionDate = null,
        )
        val command = InitiatePaymentCommand(
            tppId = "tpp-1",
            consentId = "consent-1",
            product = PaymentProduct.SEPA_CREDIT_TRANSFERS,
            payment = payment,
            idempotencyKey = "idem-3",
        )
        coEvery { consentClient.validateConsent("consent-1", "tpp-1", "PAYMENTS_INITIATE", null) } returns true

        assertThatThrownBy { runBlocking { paymentInitiationService.initiatePayment(command) } }
            .isInstanceOf(InvalidPaymentProductException::class.java)
            .hasMessageContaining("Debtor IBAN required")
    }

    @Test
    fun `initiatePayment requires creditor IBAN for SEPA payment`(): Unit = runBlocking {
        val payment = PaymentInitiation(
            endToEndIdentification = null,
            debtorAccount = sampleAccountRef("CZ6508000000192000145399"),
            instructedAmount = ObAmount("CZK", BigDecimal("50.00")),
            creditorAccount = sampleAccountRef(null),
            creditorName = "Acme",
            creditorAddress = null,
            remittanceInformationUnstructured = null,
            requestedExecutionDate = null,
        )
        val command = InitiatePaymentCommand(
            tppId = "tpp-1",
            consentId = "consent-1",
            product = PaymentProduct.SEPA_CREDIT_TRANSFERS,
            payment = payment,
            idempotencyKey = "idem-4",
        )
        coEvery {
            consentClient.validateConsent("consent-1", "tpp-1", "PAYMENTS_INITIATE", "CZ6508000000192000145399")
        } returns true

        assertThatThrownBy { runBlocking { paymentInitiationService.initiatePayment(command) } }
            .isInstanceOf(InvalidPaymentProductException::class.java)
            .hasMessageContaining("Creditor IBAN required")
    }

    @Test
    fun `initiatePayment for DOMESTIC_CZ joins VS SS KS into remittance info and uses the DOMESTIC scope`(): Unit =
        runBlocking {
            val payment = DomesticCzPayment(
                endToEndIdentification = "e2e-cz",
                debtorAccount = sampleAccountRef("CZ6508000000192000145399"),
                instructedAmount = ObAmount(" czk ", BigDecimal("250.00")),
                creditorAccount = sampleAccountRef("CZ1234567890123456789012"),
                creditorName = "Acme CZ",
                variableSymbol = "123",
                specificSymbol = "456",
                constantSymbol = "789",
                remittanceInformationUnstructured = null,
                requestedExecutionDate = null,
            )
            val command = InitiatePaymentCommand(
                tppId = "tpp-1",
                consentId = "consent-1",
                product = PaymentProduct.DOMESTIC_CZ,
                payment = payment,
                idempotencyKey = "idem-5",
            )

            coEvery {
                consentClient.validateConsent(
                    "consent-1",
                    "tpp-1",
                    "DOMESTIC_PAYMENT_INITIATE",
                    "CZ6508000000192000145399",
                )
            } returns true
            coEvery {
                transactionClient.initiatePayment(
                    debtorIban = "CZ6508000000192000145399",
                    creditorIban = "CZ1234567890123456789012",
                    creditorName = "Acme CZ",
                    amount = BigDecimal("250.00"),
                    currency = "CZK",
                    endToEndId = "e2e-cz",
                    remittanceInfo = "123/456/789",
                    idempotencyKey = "idem-5",
                )
            } returns "payment-cz-1"

            val result = paymentInitiationService.initiatePayment(command)

            assertThat(result.paymentId).isEqualTo("payment-cz-1")
            coVerify(exactly = 1) {
                transactionClient.initiatePayment(
                    debtorIban = "CZ6508000000192000145399",
                    creditorIban = "CZ1234567890123456789012",
                    creditorName = "Acme CZ",
                    amount = BigDecimal("250.00"),
                    currency = "CZK",
                    endToEndId = "e2e-cz",
                    remittanceInfo = "123/456/789",
                    idempotencyKey = "idem-5",
                )
            }
        }

    @Test
    fun `initiatePayment for SIPO zeroes the amount and targets the SIPO clearing account`(): Unit = runBlocking {
        val payment = SipoPayment(
            debtorAccount = sampleAccountRef("CZ6508000000192000145399"),
            sipoNumber = "1234567890",
            variableSymbol = "999",
            requestedExecutionDate = null,
        )
        val command = InitiatePaymentCommand(
            tppId = "tpp-1",
            consentId = "consent-1",
            product = PaymentProduct.SIPO,
            payment = payment,
            idempotencyKey = "idem-6",
        )

        coEvery {
            consentClient.validateConsent("consent-1", "tpp-1", "SIPO_PAYMENT_INITIATE", "CZ6508000000192000145399")
        } returns true
        coEvery {
            transactionClient.initiatePayment(
                debtorIban = "CZ6508000000192000145399",
                creditorIban = "CZ0000000000000000000000",
                creditorName = "SIPO",
                amount = BigDecimal.ZERO,
                currency = "CZK",
                endToEndId = "1234567890",
                remittanceInfo = "999",
                idempotencyKey = "idem-6",
            )
        } returns "payment-sipo-1"

        val result = paymentInitiationService.initiatePayment(command)

        assertThat(result.paymentId).isEqualTo("payment-sipo-1")
        assertThat(result.links.self).isEqualTo("/open-banking/v2/payments/sipo/payment-sipo-1")
    }

    @Test
    fun `getPaymentStatus delegates to transactionClient`(): Unit = runBlocking {
        coEvery { transactionClient.getPaymentStatus("payment-1") } returns PaymentStatus.ACSC

        val result = paymentInitiationService.getPaymentStatus(
            GetPaymentStatusQuery("payment-1", "tpp-1", PaymentProduct.SEPA_CREDIT_TRANSFERS),
        )

        assertThat(result).isEqualTo(PaymentStatus.ACSC)
        coVerify(exactly = 1) { transactionClient.getPaymentStatus("payment-1") }
    }

    private fun sampleAccountRef(iban: String?) = ObAccountRef(
        iban = iban,
        bban = null,
        pan = null,
        maskedPan = null,
        msisdn = null,
        currency = "CZK",
    )
}
