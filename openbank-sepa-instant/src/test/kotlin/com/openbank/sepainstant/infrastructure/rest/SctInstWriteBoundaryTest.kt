// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.rest

import com.openbank.sepainstant.application.port.`in`.SubmitSctInstCommand
import com.openbank.sepainstant.application.port.`in`.SubmitSctInstPaymentUseCase
import com.openbank.sepainstant.domain.model.SctInstPayment
import com.openbank.sepainstant.infrastructure.rest.dto.SubmitSctInstRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Who may submit a payment, and under which keys (#15016). `ROLE_API` opens the method to every service
 * account and the policy cannot see the key, so these decisions are the resource's own.
 */
class SctInstWriteBoundaryTest {
    private val useCase = mockk<SubmitSctInstPaymentUseCase>()
    private val ownKey = "psd2-payment:${UUID.randomUUID()}"

    @Test
    fun `psd2-service submits a payment under its own key`() {
        assertThat(submit(ownKey, PSD2, "ROLE_API").status).isEqualTo(201)
        verify(exactly = 1) { useCase.submit(match { it.idempotencyKey == ownKey && it.originatingTenant == null }) }
    }

    @Test
    fun `psd2-service submits nothing under any other key`() {
        listOf("customer-key-1", "psd2-payment:", "x$ownKey").forEach { refused(it, PSD2, "ROLE_API") }
    }

    @Test
    fun `nobody else submits a payment under a key of psd2-service`() {
        refused(ownKey, "openbank-edge", "ROLE_OPERATOR")
    }

    @Test
    fun `a key given only in the body is held to the same rule`() {
        refused(null, "openbank-edge", "ROLE_OPERATOR", bodyKey = ownKey)
        refused(null, PSD2, "ROLE_API", bodyKey = "customer-key-1")
    }

    @Test
    fun `another service account submits nothing, whatever the key`() {
        refused("customer-key-1", "openbank-billing", "ROLE_API")
    }

    @Test
    fun `only the verified human tenant enters the payment command`() {
        submit("staff-key", "openbank-admin-ui", "ROLE_OPERATOR", human = true)
        verify(exactly = 1) { useCase.submit(match { it.originatingTenant == "org-01" }) }
    }

    @Test
    fun `a human submission with missing provenance creates no tenant binding`() {
        submit("missing-person", "openbank-admin-ui", "ROLE_OPERATOR", human = true, personId = null)
        submit("missing-tenant", "openbank-admin-ui", "ROLE_OPERATOR", human = true, tenant = null)
        verify(exactly = 2) { useCase.submit(match { it.originatingTenant == null }) }
    }

    private fun refused(key: String?, client: String, role: String, bodyKey: String = "body-key-1") {
        assertThatThrownBy { submit(key, client, role, bodyKey) }.`as`("$client $key $bodyKey")
            .isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 0) { useCase.submit(any()) }
    }

    private fun submit(
        key: String?,
        client: String,
        role: String,
        bodyKey: String = "body-key-1",
        human: Boolean = false,
        personId: String? = "synthetic-person",
        tenant: String? = "org-01",
    ): Response {
        every { useCase.submit(any()) } answers { Uni.createFrom().item(stored(firstArg())) }
        val name = if (human) "synthetic-operator" else "service-account-$client"
        val token = mockk<JsonWebToken>(relaxed = true)
        every { token.getClaim<Any?>("tenant") } returns tenant
        every { token.getClaim<Any?>("client_id") } returns null
        every { token.getClaim<Any?>("clientId") } returns null
        every { token.getClaim<Any?>("person_id") } returns personId
        every { token.getClaim<Any?>("amr") } returns null
        every { token.name } returns name
        every { token.subject } returns "synthetic-subject"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns name
        val resource = SctInstResource(useCase, mockk(), mockk(), mockk(relaxed = true))
        resource.identity = QuarkusSecurityIdentity.builder().setPrincipal(token).addRole(role).build()
        return resource.submit(key, request(bodyKey)).await().indefinitely()
    }

    private fun request(key: String) = SubmitSctInstRequest(
        idempotencyKey = key,
        debtorAccountId = UUID.randomUUID(),
        debtorIban = "CZ6508000000192000145399",
        debtorName = "Alice Example",
        creditorIban = "DE89370400440532013000",
        creditorName = "Berlin Utility",
        creditorBic = null,
        amount = BigDecimal("10.00"),
        remittanceInfo = null,
        endToEndId = "E2E-1",
    )

    private fun stored(command: SubmitSctInstCommand) = SctInstPayment(
        idempotencyKey = command.idempotencyKey,
        debtorAccountId = command.debtorAccountId,
        debtorIban = command.debtorIban,
        debtorName = command.debtorName,
        creditorIban = command.creditorIban,
        creditorName = command.creditorName,
        creditorBic = null,
        amount = command.amount,
        remittanceInfo = null,
        endToEndId = command.endToEndId,
        executionTimeoutAt = null,
        settledAt = null,
        recalledAt = null,
        recallReason = null,
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        createdAt = OffsetDateTime.now(),
        updatedAt = OffsetDateTime.now(),
    )

    private companion object {
        const val PSD2 = "openbank-psd2"
    }
}
