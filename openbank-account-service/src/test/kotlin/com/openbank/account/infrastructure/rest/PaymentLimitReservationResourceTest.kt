// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.port.`in`.PaymentLimitReservationKey
import com.openbank.account.application.port.`in`.PaymentLimitUseCase
import com.openbank.account.application.port.`in`.ReservePaymentLimitCommand
import com.openbank.account.application.port.`in`.ReservedPaymentLimit
import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.libs.domain.money.Money
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class PaymentLimitReservationResourceTest {
    private val useCase = mockk<PaymentLimitUseCase>()
    private val account = UUID.randomUUID()
    private val payment = UUID.randomUUID()
    private val key = payment.toString()
    private val request = ReservePaymentLimitRequest(payment, BigDecimal.TEN, "CZK")

    private fun resource(client: String, username: String): PaymentLimitReservationResource {
        val token = mockk<JsonWebToken> {
            every { name } returns "unrelated-display-name"
            every { subject } returns "rail-subject"
            every { getClaim<Any?>("azp") } returns client
            every { getClaim<Any?>("preferred_username") } returns username
        }
        val identity = QuarkusSecurityIdentity.builder().setPrincipal(token).build()
        return PaymentLimitReservationResource(useCase, identity)
    }

    @ParameterizedTest
    @ValueSource(strings = ["openbank-domestic-payment", "openbank-sepa-payment", "openbank-sepa-instant"])
    fun `all three actions use the verified rail rather than a display name`(client: String): Unit = runBlocking {
        val rail = "service-account-$client"
        val resource = resource(client, rail)
        val amount = Money.of("10", "CZK")
        val row = PaymentLimitReservation(payment, account, amount, rail, reservedAt = Instant.now())
        val owner = PaymentLimitReservationKey(account, payment, rail)
        coEvery { useCase.reserve(ReservePaymentLimitCommand(account, payment, amount, rail)) } returns
            ReservedPaymentLimit(row, replayed = false)
        coEvery { useCase.confirm(owner) } returns row
        coEvery { useCase.release(owner) } returns row

        assertThat(resource.reserve(account, key, request).status).isEqualTo(201)
        assertThat(resource.confirm(account, payment, key).paymentId).isEqualTo(payment)
        assertThat(resource.release(account, payment, key).paymentId).isEqualTo(payment)
    }

    @Test
    fun `a staff login or a forged rail username fails without a policy interceptor`() {
        val name = "service-account-openbank-domestic-payment"
        for (resource in listOf(
            resource("openbank-admin-ui", "operator"),
            resource("openbank-other", name),
            resource("openbank-other", "service-account-openbank-other"),
        )) {
            assertThrows<ForbiddenException> { runBlocking { resource.reserve(account, key, request) } }
            assertThrows<ForbiddenException> { runBlocking { resource.confirm(account, payment, key) } }
            assertThrows<ForbiddenException> { runBlocking { resource.release(account, payment, key) } }
        }
    }
}
