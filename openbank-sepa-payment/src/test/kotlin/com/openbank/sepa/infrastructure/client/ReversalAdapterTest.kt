// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import com.openbank.clients.transaction.TransactionCompletionUncertainException
import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.sepa.application.port.out.ReversalUnavailableException
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class ReversalAdapterTest {
    private val client = mockk<TransactionServiceClient>()
    private val adapter = ReversalAdapter(client).also { it.self = it }
    private val original = UUID.randomUUID()
    private val reversalId = UUID.randomUUID()

    private fun answer(status: Int, txStatus: String? = "COMPLETED") {
        val builder = Response.status(status)
        if (txStatus != null) builder.entity(TransactionResponse(id = reversalId, status = txStatus, type = "REVERSAL"))
        every { client.reverseTransaction(original, any(), xApprovalId = null) } returns Uni.createFrom().item(
            builder.build(),
        )
    }

    private fun reverseFails(): Throwable =
        runCatching { runBlocking { adapter.reverseTransaction(original, "sepa-reversal-1", "AC04") } }
            .exceptionOrNull() ?: error("reverseTransaction() unexpectedly succeeded")

    @Test
    fun `completed unrelated transaction or original debit is never a reversal`() {
        for ((id, type) in listOf(reversalId to "PAYMENT", original to "REVERSAL")) {
            every { client.reverseTransaction(original, any(), xApprovalId = null) } returns Uni.createFrom().item(
                Response.ok(TransactionResponse(id = id, status = "COMPLETED", type = type)).build(),
            )
            assertThat(reverseFails()).isInstanceOf(ReversalUnavailableException::class.java)
                .hasMessageContaining("does not identify a reversal credit")
        }
    }

    @Test
    fun `a COMPLETED 200 (provider replay) or 201 is a reversal with its id`(): Unit = runBlocking {
        listOf(200, 201).forEach { code ->
            answer(code)
            val outcome = adapter.reverseTransaction(original, "sepa-reversal-1", "AC04")
            assertThat(outcome.reversed).describedAs("HTTP %d", code).isTrue()
            assertThat(outcome.reversalTransactionId).isEqualTo(reversalId)
        }
    }

    @Test
    fun `HTTP 409 is a concurrent-state conflict - never reported as reversed`() {
        answer(409, txStatus = null)
        assertThat(reverseFails()).isInstanceOf(ReversalUnavailableException::class.java).hasMessageContaining("409")
    }

    @Test
    fun `HTTP 422 refusal is not a reversal`() {
        answer(422, txStatus = null)
        assertThat(reverseFails()).isInstanceOf(ReversalUnavailableException::class.java).hasMessageContaining("422")
    }

    @Test
    fun `a pending 200 does not prove a reversal`() {
        answer(200, txStatus = "PENDING")
        assertThat(reverseFails()).isExactlyInstanceOf(ReversalUnavailableException::class.java)
            .hasCauseExactlyInstanceOf(TransactionCompletionUncertainException::class.java)
        verify(exactly = 1) { client.reverseTransaction(original, any(), xApprovalId = null) }
    }

    @Test
    fun `a pending 202 stops the retry and retains the uncertain completion`() {
        answer(202, txStatus = "PENDING")
        assertPendingApproval()
    }

    @Test
    fun `a 202 does not prove a reversal even if the body says COMPLETED`() {
        answer(202, txStatus = "COMPLETED")
        assertPendingApproval()
    }

    @Test
    fun `a 202 without a transaction body never books or submits another vote`() {
        answer(202, txStatus = null)
        assertPendingApproval()
    }

    private fun assertPendingApproval() {
        val failure = reverseFails()
        assertThat(failure).isExactlyInstanceOf(ReversalUnavailableException::class.java)
            .hasMessageContaining("Unexpected HTTP 202")
            .hasMessageContaining("independent approval pending")
            .hasCauseExactlyInstanceOf(TransactionCompletionUncertainException::class.java)
        assertThat((failure.cause as TransactionCompletionUncertainException).status).isEqualTo(202)
        verify(exactly = 1) { client.reverseTransaction(original, any(), xApprovalId = null) }
        confirmVerified(client)
    }
}
