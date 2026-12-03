// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.application.port.`in`.DomesticPaymentUseCase
import com.openbank.domestic.infrastructure.rest.dto.CreateDomesticPaymentRequest
import com.openbank.domestic.infrastructure.rest.dto.InitiationOriginRequest
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.container.ContainerRequestContext
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.Optional
import java.util.UUID

/**
 * ADR-0400 D7 — the rail half of "only customer-edge may say where a payment came from", decided
 * before the use case runs. A unit test on purpose: the IT's non-edge caller was refused for other
 * reasons first, so removing this check left it green (CI sabotage d-edge).
 */
class DomesticPaymentOriginGateTest {
    private val useCase = mockk<DomesticPaymentUseCase>()

    private fun resource(client: String) = DomesticPaymentResource(
        useCase,
        mockk(relaxed = true),
        InitiatorScopes(Optional.empty()),
    ).apply {
        val token = mockk<JsonWebToken> {
            every { subject } returns UUID.randomUUID().toString()
            every { getClaim<Any?>("azp") } returns client
            every { getClaim<Any?>("preferred_username") } returns "service-account-$client"
            every { getClaim<Any?>(any()) } answers {
                when (firstArg<String>()) {
                    "azp" -> client
                    "preferred_username" -> "service-account-$client"
                    else -> null
                }
            }
        }
        identity = mockk<SecurityIdentity> { every { principal } returns token }
    }

    private fun request() = CreateDomesticPaymentRequest(
        debtorAccountId = UUID.randomUUID(),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Alice Example",
        creditorAccountNumber = "9876543211",
        creditorBankCode = "0100",
        creditorName = "Brno Utility",
        amount = BigDecimal("100.00"),
        currency = "CZK",
        variableSymbol = null,
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = null,
        priority = "STANDARD",
        statementLabel = null,
        endToEndId = null,
        initiationOrigin = InitiationOriginRequest("MCP_PROPOSAL", UUID.randomUUID(), "mcp-hosted-reference"),
    )

    @Test
    fun `a payments service that names an origin is refused before anything is created`() {
        assertThatThrownBy {
            runBlocking {
                resource(
                    "openbank-transaction",
                ).createPayment(request(), "k", mockk<ContainerRequestContext>(relaxed = true))
            }
        }.isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { useCase.createPayment(any()) }
    }
}
