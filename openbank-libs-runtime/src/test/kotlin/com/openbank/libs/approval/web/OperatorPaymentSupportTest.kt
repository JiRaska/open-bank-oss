// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InMemoryApprovalStore
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test

class OperatorPaymentSupportTest {
    private val store = InMemoryApprovalStore()
    private val mapper = ObjectMapper()
    private val domestic = OperatorPaymentSupport(store, mapper, "operator.domestic-payment.create")
    private val sepa = OperatorPaymentSupport(store, mapper, "operator.sepaPayment.create")
    private val order = mapOf("amount" to "12.30", "creditor" to "Test beneficiary", "currency" to "CZK")
    private val maker = staff("maker")
    private val checker = staff("checker")

    private fun staff(account: String, person: String? = account, strong: Boolean = true): SecurityIdentity {
        val token = mockk<JsonWebToken> {
            every { name } returns account
            every { subject } returns "user-$account"
            every { getClaim<Any?>("preferred_username") } returns account
            every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
            every { getClaim<Any?>("person_id") } returns person
            every { getClaim<Any?>("amr") } returns if (strong) listOf("pwd", "otp") else listOf("pwd")
        }
        return mockk { every { principal } returns token }
    }

    @Test
    fun `the maker only parks and no payment data enters the queue`(): Unit = runBlocking {
        val receipt = domestic.propose(maker, order)
        val row = store.find(receipt.approvalId)!!
        assertThat(row.status).isEqualTo(ApprovalStatus.PENDING)
        assertThat(row.requestFingerprint).isEqualTo(receipt.orderDigest)
        assertThat(row.summary).doesNotContain("Test beneficiary", "12.30")
        assertThat(receipt.state.name).isEqualTo("PENDING")
        assertThat(receipt.released).isFalse()
        assertThat(domestic.inspect(checker, row.id)).isEqualTo(receipt)
    }

    @Test
    fun `reject weak or unidentified people, same maker and their second account`(): Unit = runBlocking {
        val receipt = domestic.propose(maker, order)
        val id = receipt.approvalId
        for (person in listOf(staff("other", null), staff("other", strong = false), staff("service-account-pay"))) {
            assertThatThrownBy { runBlocking { domestic.propose(person, order) } }
                .isInstanceOf(ForbiddenException::class.java)
        }
        for (person in listOf(maker, staff("MAKER", "different"), staff("other", "MAKER"), staff("other", null))) {
            assertThatThrownBy { runBlocking { domestic.inspect(person, id) } }
                .isInstanceOf(ForbiddenException::class.java)
            assertThatThrownBy { runBlocking { domestic.decide(person, id, order, true) } }
                .isInstanceOf(ForbiddenException::class.java)
        }
        assertThat(store.findPending()).hasSize(1)
    }

    @Test
    fun `a missing person binding prevents any disposition`(): Unit = runBlocking {
        val receipt = domestic.propose(maker, order)
        val row = store.find(receipt.approvalId)!!
        val old = object : ApprovalStore by store {
            override suspend fun find(id: String) = row.copy(makerPersonId = null)
        }
        val service = OperatorPaymentSupport(old, mapper, row.action)
        assertThatThrownBy { runBlocking { service.decide(checker, row.id, order, false) } }
            .isInstanceOf(ForbiddenException::class.java)
        assertThat(store.findPending()).hasSize(1)
    }

    @Test
    fun `a wrong rail or any changed field cannot decide`(): Unit = runBlocking {
        val id = domestic.propose(maker, order).approvalId
        assertThatThrownBy { runBlocking { sepa.inspect(checker, id) } }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { runBlocking { domestic.decide(checker, id, order, null) } }
            .isInstanceOf(BadRequestException::class.java)
        for (key in order.keys) {
            assertThatThrownBy { runBlocking { domestic.decide(checker, id, order + (key to "different"), true) } }
                .isInstanceOf(WebApplicationException::class.java)
        }
        assertThat(store.find(id)!!.status).isEqualTo(ApprovalStatus.PENDING)
    }

    @Test
    fun `a second person may attest exactly once and never causes an execution claim`(): Unit = runBlocking {
        for (accept in listOf(true, false)) {
            val receipt = sepa.propose(maker, order)
            val id = receipt.approvalId
            val result = sepa.decide(checker, id, order, accept)
            assertThat(result.state.name).isEqualTo(if (accept) "AWAITING_SIGNATURE" else "REJECTED")
            assertThat(result.released).isFalse()
            assertThat(result.orderDigest).isEqualTo(receipt.orderDigest)
            assertThatThrownBy { runBlocking { sepa.decide(checker, id, order, !accept) } }
                .isInstanceOf(WebApplicationException::class.java)
            val saved = store.find(id)!!
            assertThat(saved.decidedBy).isEqualTo("checker")
            assertThat(saved.status).isEqualTo(if (accept) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED)
        }
    }
}
