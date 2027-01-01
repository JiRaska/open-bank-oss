// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.rest

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.domain.money.Money
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.ReserveResult
import com.openbank.sepa.application.port.`in`.CreateSepaPaymentCommand
import com.openbank.sepa.application.port.`in`.SepaPaymentUseCase
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.infrastructure.rest.dto.CreateSepaPaymentRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Which keys a caller may create a payment under (#15016). The policy sees the caller but not the key, so
 * the create endpoint itself has to refuse, before the key is reserved or the payment is stored.
 */
class SepaPaymentWriteBoundaryTest {
    private val useCase = mockk<SepaPaymentUseCase>()
    private val store = mockk<IdempotencyStore>(relaxed = true)
    private val ownKey = "psd2-payment:${UUID.randomUUID()}"

    @Test
    fun `psd2-service creates a payment under its own key`() {
        assertThat(create(ownKey, PSD2, "ROLE_API").status).isEqualTo(201)
        coVerify(exactly = 1) { useCase.createPayment(match { it.idempotencyKey == ownKey }) }
    }

    @Test
    fun `psd2-service creates nothing under any other key`() {
        listOf("customer-key-1", "psd2-payment:", "x$ownKey").forEach { refused(it, PSD2, "ROLE_API") }
    }

    @Test
    fun `nobody else creates a payment under a key of psd2-service`() {
        refused(ownKey, "openbank-edge", "ROLE_OPERATOR")
        refused(ownKey, "openbank-standing-order", "ROLE_API")
    }

    private fun refused(key: String, client: String, role: String) {
        assertThatThrownBy { create(key, client, role) }.`as`("$client $key")
            .isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { store.reserve(any(), any(), any(), any()) }
        coVerify(exactly = 0) { useCase.createPayment(any()) }
    }

    private fun create(key: String, client: String, role: String): Response {
        coEvery { store.reserve(any(), any(), any(), any()) } returns ReserveResult.Reserved
        coEvery { useCase.createPayment(any()) } answers { stored(firstArg()) }
        val name = "service-account-$client"
        val token = mockk<JsonWebToken>(relaxed = true)
        every { token.name } returns name
        every { token.subject } returns "synthetic-subject"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns name
        val resource = SepaPaymentResource(useCase, mockk(), store, jacksonObjectMapper().findAndRegisterModules())
        resource.identity = QuarkusSecurityIdentity.builder().setPrincipal(token).addRole(role).build()
        return runBlocking { resource.createPayment(request(), key) }
    }

    private fun request() = CreateSepaPaymentRequest(
        type = "SCT",
        debtorAccountId = UUID.randomUUID(),
        debtorIban = "CZ6508000000192000145399",
        debtorName = "Alice Example",
        creditorIban = "DE89370400440532013000",
        creditorName = "Berlin Utility",
        creditorBic = null,
        amount = BigDecimal("10.00"),
        currency = "EUR",
        remittanceInfo = null,
        endToEndId = "E2E-1",
    )

    private fun stored(command: CreateSepaPaymentCommand) = SepaPayment(
        id = UUID.randomUUID(),
        idempotencyKey = command.idempotencyKey,
        type = SepaPaymentType.SCT,
        status = SepaPaymentStatus.RECEIVED,
        debtorAccountId = command.debtorAccountId,
        debtorIban = command.debtorIban,
        debtorName = command.debtorName,
        creditorIban = command.creditorIban,
        creditorName = command.creditorName,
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
