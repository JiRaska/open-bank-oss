// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.web.PaymentProposalReceipt
import com.openbank.libs.idempotency.IdempotencyRecord
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.idempotency.ReserveResult
import com.openbank.sepa.infrastructure.rest.dto.CreateSepaPaymentRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

class OperatorPaymentResourceTest {
    private val store = mockk<ApprovalStore>()
    private val mapper = ObjectMapper()
    private val cache = mockk<IdempotencyStore>()
    private val subject = OperatorPaymentResource(store, mapper, cache)
    private val key = UUID.randomUUID().toString()
    private val account = UUID.randomUUID().toString()
    private val scope = IdempotencyScope("sepa-payment", account)
    private val path = "/api/v1/sepa-payments/operator-proposals"
    private val order = CreateSepaPaymentRequest(
        type = "SCT",
        debtorAccountId = UUID.fromString("46e63207-7cae-4024-8e44-0123456789ab"),
        debtorIban = "DE89370400440532013000",
        debtorName = "Sample payer",
        creditorIban = "GB82WEST12345698765432",
        creditorName = "Sample recipient",
        creditorBic = null,
        amount = BigDecimal("12.30"),
        currency = "EUR",
        remittanceInfo = null,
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
        assertThatThrownBy { runBlocking { subject.propose(order, key) } }.isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun staff() {
        val token = mockk<JsonWebToken>()
        every { token.name } returns "maker"
        every { token.subject } returns account
        val claims = mapOf(
            "azp" to "openbank-admin-ui",
            "preferred_username" to "maker",
            "sub" to account,
            "auth_time" to Instant.now().epochSecond,
            "acr" to "passkey-stepup",
            "amr" to listOf("webauthn"),
            "person_id" to "person-a",
        )
        every<Any?> { token.getClaim<Any?>(any<String>()) } answers { claims[firstArg<String>()] }
        subject.identity = mockk {
            every { principal } returns token
            every { roles } returns setOf("ROLE_PAYMENTS")
        }
    }

    @Test
    fun `no key means neither parking nor deciding`() {
        staff()
        val request = OperatorPaymentDecision(true, order)
        assertThatThrownBy { runBlocking { subject.propose(order, null) } }
            .isInstanceOf(BadRequestException::class.java)
        val id = UUID.randomUUID()
        assertThatThrownBy { runBlocking { subject.decide(id, request, null) } }
            .isInstanceOf(BadRequestException::class.java)
        coVerify(exactly = 0) { cache.reserve(any(), any(), any(), any()) }
    }

    @Test
    fun `a checker retry returns the saved decision without voting a second time`(): Unit = runBlocking {
        staff()
        val id = UUID.randomUUID()
        val decision = OperatorPaymentDecision(true, order)
        val hash = RequestFingerprints.of(mapper, "POST", "$path/$id/decision", listOf("person-a", decision))
        val row = IdempotencyRecord(key, 200, "{}", OffsetDateTime.now(), hash)
        coEvery { cache.reserve(scope, key, hash, WINDOW) } returns ReserveResult.Replay(row)
        val response = subject.decide(id, decision, key)
        assertThat(response.status).isEqualTo(Response.Status.OK.statusCode)
        assertThat(response.getHeaderString("X-Idempotency-Replayed")).isEqualTo("true")
        coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }
    }

    @Test
    fun `only a pending bound approval is parked`(): Unit = runBlocking {
        staff()
        val hash = RequestFingerprints.of(mapper, "POST", path, listOf("person-a", order))
        coEvery { cache.reserve(scope, key, hash, WINDOW) } returns ReserveResult.Reserved
        coEvery { cache.save(scope, key, hash, 202, any(), WINDOW) } returns Unit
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
        val result = subject.propose(order, key)
        assertThat(result.status).isEqualTo(Response.Status.ACCEPTED.statusCode)
        val receipt = result.entity as PaymentProposalReceipt
        assertThat(receipt.state.name).isEqualTo("PENDING")
        assertThat(receipt.approvalId).isEqualTo(approvalId)
        assertThat(receipt.orderDigest).isEqualTo(command.captured.fingerprint)
        assertThat(receipt.released).isFalse()
        val json = mapper.writeValueAsString(receipt)
        coVerify(exactly = 1) { cache.save(scope, key, hash, 202, json, WINDOW) }
        val row = IdempotencyRecord(key, 202, json, OffsetDateTime.now(), hash)
        coEvery { cache.reserve(scope, key, hash, WINDOW) } returns ReserveResult.Replay(row)
        val replay = subject.propose(order, key)
        assertThat(replay.entity).isEqualTo(json)
        assertThat(replay.status).isEqualTo(result.status)
        coVerify(exactly = 1) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { store.markExecuted(any()) }
    }

    @Test
    fun `only the console scheme and a single payer are accepted`() {
        subject.identity = mockk()
        val invalidOrders = listOf(
            order.copy(currency = "USD"),
            order.copy(amount = BigDecimal.ZERO),
            order.copy(debtorIban = order.debtorIban.lowercase()),
            order.copy(creditorIban = order.creditorIban.replaceRange(2, 4, "00")),
        )
        for (invalid in invalidOrders) {
            assertThatThrownBy { runBlocking { subject.propose(invalid, key) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
    }

    private companion object {
        const val WINDOW = IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS
        const val ACTION = "operator.sepaPayment.create"
    }
}
