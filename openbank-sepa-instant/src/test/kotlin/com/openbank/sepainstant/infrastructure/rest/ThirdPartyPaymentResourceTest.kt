// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.rest

import com.openbank.sepainstant.application.port.out.SctInstPaymentRepository
import com.openbank.sepainstant.application.usecase.ThirdPartyPaymentLookup
import com.openbank.sepainstant.domain.model.SctInstPayment
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ForbiddenException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.util.UUID

class ThirdPartyPaymentResourceTest {
    private val payments = mockk<SctInstPaymentRepository>()
    private val initiation = UUID.randomUUID()

    @Test
    fun `psd2-service finds the payment made for its initiation`() {
        val made = UUID.randomUUID()
        val payment = mockk<SctInstPayment> { every { paymentId } returns made }
        every { payments.findByIdempotencyKey("psd2-payment:$initiation") } returns Uni.createFrom().item(payment)

        assertThat(find()).isEqualTo(ThirdPartyPaymentAnswer("FOUND", made))
    }

    @Test
    fun `an initiation that made no payment is unknown`() {
        every { payments.findByIdempotencyKey("psd2-payment:$initiation") } returns
            Uni.createFrom().nullItem()

        assertThat(find()).isEqualTo(ThirdPartyPaymentAnswer("UNKNOWN", null))
    }

    @Test
    fun `another client is refused before anything is looked up, whatever name it bears`() {
        listOf("service-account-openbank-billing", PSD2).forEach { name ->
            assertThatThrownBy { find(name, azp = "openbank-billing") }.isInstanceOf(ForbiddenException::class.java)
        }
        verify(exactly = 0) { payments.findByIdempotencyKey(any()) }
    }

    private fun find(name: String = PSD2, azp: String = "openbank-psd2"): Any? {
        val token = mockk<JsonWebToken>(relaxed = true)
        every { token.name } returns name
        every { token.subject } returns "synthetic-subject"
        every { token.getClaim<Any?>("azp") } returns azp
        every { token.getClaim<Any?>("preferred_username") } returns name
        val identity = QuarkusSecurityIdentity.builder().setPrincipal(token).addRole("ROLE_API").build()
        val resource = ThirdPartyPaymentResource(ThirdPartyPaymentLookup(payments), identity)
        return resource.find(initiation).await().indefinitely().entity
    }

    private companion object {
        const val PSD2 = "service-account-openbank-psd2"
    }
}
