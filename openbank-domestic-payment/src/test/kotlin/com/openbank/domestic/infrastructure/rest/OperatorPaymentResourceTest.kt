// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.domestic.infrastructure.rest.dto.CreateDomesticPaymentRequest
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.web.PaymentProposalReceipt
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

class OperatorPaymentResourceTest {
    private val store = mockk<ApprovalStore>()
    private val subject = OperatorPaymentResource(store, ObjectMapper())
    private val order = CreateDomesticPaymentRequest(
        debtorAccountId = UUID.fromString("46e63207-7cae-4024-8e44-0123456789ab"),
        debtorAccountNumber = "19",
        debtorBankCode = "0800",
        debtorName = "Sample payer",
        creditorAccountNumber = "27",
        creditorBankCode = "0800",
        creditorName = "Sample recipient",
        amount = BigDecimal("12.30"),
        currency = "CZK",
        variableSymbol = null,
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = null,
        transferScope = "INTERNAL_CLIENT",
        priority = "STANDARD",
        statementLabel = null,
        endToEndId = null,
    )

    @Test
    fun `service identities cannot even park orders`() {
        val token = mockk<JsonWebToken> {
            every { name } returns "service-account-fake"
            every { subject } returns "service-account-fake"
            every { getClaim<Any?>("azp") } returns "service-account"
            every { getClaim<Any?>("person_id") } returns "person-b"
            every { getClaim<Any?>("amr") } returns listOf("otp")
            every { getClaim<Any?>("preferred_username") } returns "service-account-fake"
        }
        subject.identity = mockk { every { principal } returns token }
        assertThatThrownBy { runBlocking { subject.propose(order) } }.isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `only a pending bound approval is parked`(): Unit = runBlocking {
        val token = mockk<JsonWebToken> {
            every { name } returns "maker"
            every { subject } returns "subject"
            every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
            every { getClaim<Any?>("person_id") } returns "person-a"
            every { getClaim<Any?>("amr") } returns listOf("otp")
            every { getClaim<Any?>("preferred_username") } returns "maker"
        }
        subject.identity = mockk { every { principal } returns token }
        val command = slot<ApprovalRequestBinding>()
        val approvalId = "f5b69777-9999-4111-8c11-0123456789ab"
        coEvery {
            store.createByPerson(ACTION, null, "maker", "person-a", 900L, capture(command), any())
        } coAnswers {
            PendingApproval(
                id = approvalId,
                action = ACTION,
                resourceId = null,
                makerId = "maker",
                status = ApprovalStatus.PENDING,
                createdAt = OffsetDateTime.parse("2026-04-04T10:12:34Z"),
                requestFingerprint = command.captured.fingerprint,
                makerPersonId = "person-a",
            )
        }
        val result = subject.propose(order)
        assertThat(result.status).isEqualTo(Response.Status.ACCEPTED.statusCode)
        val receipt = result.entity as PaymentProposalReceipt
        assertThat(receipt.state.name).isEqualTo("PENDING")
        assertThat(receipt.approvalId).isEqualTo(approvalId)
        assertThat(receipt.orderDigest).isEqualTo(command.captured.fingerprint)
        assertThat(receipt.released).isFalse()
        coVerify(exactly = 0) { store.markExecuted(any()) }
    }

    @Test
    fun `only the console scheme and a single payer are accepted`() {
        subject.identity = mockk()
        for (invalid in listOf(order.copy(currency = "USD"), order.copy(amount = BigDecimal.ZERO))) {
            assertThatThrownBy { runBlocking { subject.propose(invalid) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
    }

    private companion object {
        const val ACTION = "operator.domestic-payment.create"
    }
}
