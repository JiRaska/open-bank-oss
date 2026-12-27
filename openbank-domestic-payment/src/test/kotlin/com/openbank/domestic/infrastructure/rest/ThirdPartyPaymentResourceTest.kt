// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.usecase.ThirdPartyPaymentLookup
import com.openbank.domestic.domain.model.DomesticPayment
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
import java.util.Optional
import java.util.UUID

class ThirdPartyPaymentResourceTest {
    private val payments = mockk<DomesticPaymentRepository>()
    private val initiation = UUID.randomUUID()

    @Test
    fun `psd2-service finds the payment made for its initiation`() {
        val made = UUID.randomUUID()
        val payment = mockk<DomesticPayment> {
            every { id } returns made
            every { initiatedByPsd2 } returns true
        }
        coEvery { payments.findByIdempotencyKey("psd2-payment:$initiation") } returns payment

        assertThat(find()).isEqualTo(ThirdPartyPaymentAnswer("FOUND", made))
    }

    @Test
    fun `an initiation that made no payment is unknown`() {
        coEvery { payments.findByIdempotencyKey("psd2-payment:$initiation") } returns null

        assertThat(find()).isEqualTo(ThirdPartyPaymentAnswer("UNKNOWN", null))
    }

    @Test
    fun `another client is refused before anything is looked up, whatever name it bears`() {
        listOf("service-account-openbank-billing", PSD2).forEach { name ->
            assertThatThrownBy { find(name, azp = "openbank-billing") }.isInstanceOf(ForbiddenException::class.java)
        }
        coVerify(exactly = 0) { payments.findByIdempotencyKey(any()) }
    }

    private fun find(name: String = PSD2, azp: String = "openbank-psd2"): Any? {
        val token = mockk<JsonWebToken>(relaxed = true)
        every { token.name } returns name
        every { token.subject } returns "synthetic-subject"
        every { token.getClaim<Any?>("azp") } returns azp
        every { token.getClaim<Any?>("preferred_username") } returns name
        val identity = QuarkusSecurityIdentity.builder().setPrincipal(token).addRole("ROLE_API").build()
        val scopes = InitiatorScopes(Optional.empty())
        val resource = ThirdPartyPaymentResource(ThirdPartyPaymentLookup(payments), identity, scopes)
        return runBlocking { resource.find(initiation) }.entity
    }

    private companion object {
        const val PSD2 = "service-account-openbank-psd2"
    }
}
