// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.application.port.`in`.DomesticPaymentUseCase
import com.openbank.domestic.application.usecase.DomesticPaymentNotFoundException
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.rest.dto.DomesticPaymentResponse
import com.openbank.libs.domain.money.Money
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * Who may read a payment through the machine-reachable `GET /{paymentId}` (#15016). `ROLE_API` opens
 * the method to every service account, so these decisions are the resource's own. Coverage says
 * nothing about them: JAX-RS classes are excluded from Kover.
 */
class DomesticPaymentReadBoundaryTest {
    private val useCase = mockk<DomesticPaymentUseCase>()
    private val ownKey = "psd2-payment:${UUID.randomUUID()}"

    @Test
    fun `psd2-service reads a payment made under its own key`() {
        val payment = payment(ownKey)
        assertThat(read(payment, PSD2).id).isEqualTo(payment.id)
    }

    @Test
    fun `psd2-service is told that any other payment does not exist`() {
        listOf("customer-key-1", "psd2-payment:", "x$ownKey").forEach { key ->
            assertThatThrownBy { read(payment(key), PSD2) }.`as`(key)
                .isInstanceOf(DomesticPaymentNotFoundException::class.java)
        }
    }

    @Test
    fun `psd2-service sees a held payment as received`() {
        assertThat(read(payment(ownKey, DomesticPaymentStatus.HELD), PSD2).status)
            .isEqualTo(DomesticPaymentStatus.RECEIVED)
    }

    @Test
    fun `psd2-service is not told which control rejected a payment`() {
        val rejected = payment(ownKey, DomesticPaymentStatus.REJECTED)
            .copy(rejectReason = DomesticRejectReason.SANCTIONS_HIT, rejectDetail = "list entry 42")
        val shown = read(rejected, PSD2)
        assertThat(shown.status).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(shown.rejectReason).isEqualTo(DomesticRejectReason.DECLINED)
        assertThat(shown.rejectDetail).isNull()
    }

    @Test
    fun `another service account is refused before the payment is looked up`() {
        assertThatThrownBy { read(payment(ownKey), "openbank-billing") }.isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { useCase.getPayment(any()) }
    }

    @Test
    fun `the psd2 name on another client's token is refused before the payment is looked up`() {
        assertThatThrownBy { read(payment(ownKey), "openbank-billing", username = "service-account-$PSD2") }
            .isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { useCase.getPayment(any()) }
    }

    private fun read(
        payment: DomesticPayment,
        client: String,
        username: String = "service-account-$client",
    ): DomesticPaymentResponse {
        coEvery { useCase.getPayment(payment.id) } returns payment
        val resource = DomesticPaymentResource(useCase, mockk(relaxed = true), InitiatorScopes(Optional.empty()))
        val token = mockk<JsonWebToken> {
            every { name } returns username
            every { subject } returns UUID.randomUUID().toString()
            every { getClaim<Any?>(any<String>()) } answers {
                when (firstArg<String>()) {
                    "azp" -> client
                    "preferred_username" -> username
                    else -> null
                }
            }
        }
        resource.identity = mockk<SecurityIdentity> {
            every { principal } returns token
            every { hasRole(any()) } answers { firstArg<String>() == "ROLE_API" }
        }
        return runBlocking { resource.getPayment(payment.id) }.entity as DomesticPaymentResponse
    }

    private fun payment(key: String, status: DomesticPaymentStatus = DomesticPaymentStatus.VALIDATED) = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = key,
        initiatedByPsd2 = true,
        status = status,
        debtorAccountId = UUID.randomUUID(),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Alice Example",
        creditorAccountNumber = "9876543211",
        creditorBankCode = "0100",
        creditorName = "Brno Utility",
        amount = Money.of(BigDecimal("100.00"), "CZK"),
        variableSymbol = null,
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = null,
        priority = DomesticPaymentPriority.STANDARD,
        transferScope = DomesticTransferScope.EXTERNAL,
        technicalAccountCode = null,
        statementLabel = null,
        endToEndId = "E2E-1",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private companion object {
        const val PSD2 = "openbank-psd2"
    }
}
