// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.application.usecase.refundTransaction
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.refundRequest
import com.openbank.transaction.domain.model.refundablePayment
import com.openbank.transaction.infrastructure.client.JournalResponse
import com.openbank.transaction.infrastructure.client.LedgerCallGuard
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import io.temporal.failure.ApplicationFailure
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.time.Instant
import java.util.UUID

class RefundPostingTest {
    private val ledger: LedgerCallGuard = mockk()
    private val payment = refundablePayment()
    private val refund = refundTransaction(refundRequest(payment), payment, Instant.parse("2026-12-03T09:00:00Z"))

    @ParameterizedTest
    @ValueSource(ints = [400, 404, 409, 422])
    fun `a refund the ledger refuses for good ends instead of being retried without a limit`(status: Int) {
        journals()
        val failure = post(refund, WebApplicationException(status))
        assertThat(failure).isInstanceOf(ApplicationFailure::class.java)
        assertThat((failure as ApplicationFailure).isNonRetryable).isTrue()
    }

    @Test
    fun `a refusal of a refund that is already in the ledger is a posting, not a second payment by hand`() {
        val journal = UUID.randomUUID()
        journals(JournalResponse(journal, refund.id, "POSTED"))
        val posted = runBlocking { ledger.postingOrRefusal(refund) { throw WebApplicationException(409) } }
        assertThat(posted).isEqualTo(journal)
    }

    @Test
    fun `when the ledger cannot say whether it posted, the refund is retried`() {
        every { ledger.journalsOf(refund.id) } returns Uni.createFrom().failure(IOException("no answer"))
        assertThat(post(refund, WebApplicationException(409))).isInstanceOf(IOException::class.java)
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 403, 408, 429, 500, 503])
    fun `an answer that can change is retried`(status: Int) {
        val answer = WebApplicationException(Response.status(status).build())
        assertThat(post(refund, answer)).isSameAs(answer)
    }

    @Test
    fun `other payments keep their behaviour`() {
        val answer = WebApplicationException(422)
        assertThat(post(payment, answer)).isSameAs(answer)
        verify(exactly = 0) { ledger.journalsOf(any()) }
    }

    private fun journals(vararg found: JournalResponse) {
        every { ledger.journalsOf(refund.id) } returns Uni.createFrom().item(found.toList())
    }

    private fun post(transaction: Transaction, answer: Exception): Throwable? = runCatching {
        runBlocking { ledger.postingOrRefusal(transaction) { throw answer } }
    }.exceptionOrNull()
}
