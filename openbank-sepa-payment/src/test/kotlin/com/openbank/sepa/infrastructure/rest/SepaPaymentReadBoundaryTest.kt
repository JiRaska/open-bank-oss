// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.rest

import com.openbank.libs.domain.money.Money
import com.openbank.sepa.application.port.`in`.SepaPaymentUseCase
import com.openbank.sepa.application.usecase.SepaPaymentNotFoundException
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaRejectReason
import com.openbank.sepa.infrastructure.rest.dto.SepaPaymentResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Who may read a payment through the machine-reachable `GET /{paymentId}` (#15016). `ROLE_API` opens the
 * method to every service account, so these decisions are the resource's own.
 */
class SepaPaymentReadBoundaryTest {
    private val useCase = mockk<SepaPaymentUseCase>()
    private val ownKey = "psd2-payment:${UUID.randomUUID()}"

    @Test
    fun `psd2-service reads its own payment, without the reason of a rejection`() {
        val rejected = payment(ownKey).copy(
            status = SepaPaymentStatus.REJECTED,
            rejectReason = SepaRejectReason.SANCTIONS_HIT,
            rejectDetail = "list entry 42",
        )
        val shown = read(rejected, PSD2)
        assertThat(shown.id).isEqualTo(rejected.id)
        assertThat(shown.status).isEqualTo(SepaPaymentStatus.REJECTED)
        assertThat(shown.rejectReason).isNull()
        assertThat(shown.rejectDetail).isNull()
    }

    @Test
    fun `staff still see why a payment was rejected`() {
        val rejected = payment("customer-key-1").copy(rejectReason = SepaRejectReason.SANCTIONS_HIT)
        assertThat(read(rejected, "openbank-admin-ui", name = "operator-1", role = "ROLE_OPERATOR").rejectReason)
            .isEqualTo(SepaRejectReason.SANCTIONS_HIT)
    }

    @Test
    fun `the customer edge reads that rejection as declined`() {
        val rejected = payment("customer-key-1").copy(rejectReason = SepaRejectReason.SANCTIONS_HIT)
        assertThat(read(rejected, "openbank-edge", role = "ROLE_OPERATOR").rejectReason)
            .isEqualTo(SepaRejectReason.DECLINED)
    }

    @Test
    fun `psd2-service is told that any other payment does not exist`() {
        listOf("customer-key-1", "psd2-payment:", "x$ownKey").forEach { key ->
            assertThatThrownBy { read(payment(key), PSD2) }.`as`(key)
                .isInstanceOf(SepaPaymentNotFoundException::class.java)
        }
    }

    @Test
    fun `another client is refused before the payment is looked up, whatever name it bears`() {
        listOf("service-account-openbank-billing", "service-account-$PSD2").forEach { name ->
            assertThatThrownBy { read(payment(ownKey), "openbank-billing", name) }.`as`(name)
                .isInstanceOf(ForbiddenException::class.java)
        }
        coVerify(exactly = 0) { useCase.getPayment(any()) }
    }

    private fun read(
        payment: SepaPayment,
        client: String,
        name: String = "service-account-$client",
        role: String = "ROLE_API",
    ): SepaPaymentResponse {
        coEvery { useCase.getPayment(payment.id) } returns payment
        val token = mockk<JsonWebToken>(relaxed = true)
        every { token.name } returns name
        every { token.subject } returns "synthetic-subject"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns name
        val resource = SepaPaymentResource(useCase, mockk(), mockk(), mockk())
        resource.identity = QuarkusSecurityIdentity.builder().setPrincipal(token).addRole(role).build()
        return runBlocking { resource.getPayment(payment.id) }.entity as SepaPaymentResponse
    }

    private fun payment(key: String) = SepaPayment(
        id = UUID.randomUUID(),
        idempotencyKey = key,
        type = SepaPaymentType.SCT,
        status = SepaPaymentStatus.RECEIVED,
        debtorAccountId = UUID.randomUUID(),
        debtorIban = "CZ6508000000192000145399",
        debtorName = "Alice Example",
        creditorIban = "DE89370400440532013000",
        creditorName = "Berlin Utility",
        creditorBic = null,
        amount = Money.of(BigDecimal("10.00"), "EUR"),
        remittanceInfo = null,
        endToEndId = "E2E-1",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        completedAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private companion object {
        const val PSD2 = "openbank-psd2"
    }
}
