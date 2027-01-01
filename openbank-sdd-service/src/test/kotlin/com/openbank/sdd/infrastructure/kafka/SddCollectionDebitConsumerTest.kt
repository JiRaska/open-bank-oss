// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sdd.infrastructure.kafka

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.clients.transaction.TransactionCompletionUncertainException
import com.openbank.clients.transaction.TransactionHttpException
import com.openbank.clients.transaction.model.InitiateTransactionRequest
import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.libs.messaging.EventRetry
import com.openbank.sdd.infrastructure.client.TransactionServiceClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class SddCollectionDebitConsumerTest {

    private val mapper = jacksonObjectMapper()
    private val transactionClient = mockk<TransactionServiceClient>()
    private val consumer = SddCollectionDebitConsumer(mapper, transactionClient)

    private val mandateId = UUID.fromString("00000000-0000-0000-0000-0000000000d1")
    private val accountId = UUID.fromString("00000000-0000-0000-0000-0000000000d2")

    private fun collectionAuthorisedEvent(
        eventType: String = "sdd.collection.authorised.v1",
        amount: String = "2200.00",
        currency: String = "EUR",
    ): String = mapper.writeValueAsString(
        mapOf(
            "eventType" to eventType,
            "mandateId" to mandateId,
            "accountId" to accountId,
            "debtorIban" to "DE89370400440532013001",
            "creditorIdentifier" to "DE98ZZZ09999999999",
            "umr" to "UMR-2026-001",
            "scheme" to "CORE",
            "sequenceType" to "RCUR",
            "amount" to amount.toBigDecimal(),
            "currency" to currency,
            "dueDate" to "2026-07-13",
            "occurredAt" to "2026-07-13T10:00:00Z",
        ),
    )

    private fun created(): Response =
        Response.status(201).entity(TransactionResponse(id = UUID.randomUUID(), status = "COMPLETED")).build()

    @Test
    fun `books the debtor debit for a collection-authorised event and swallows a 2xx as success`(): Unit = runBlocking {
        val req = slot<InitiateTransactionRequest>()
        every { transactionClient.initiateTransaction(capture(req)) } returns
            Uni.createFrom().item(created())

        consumer.consume(collectionAuthorisedEvent())

        assertThat(req.captured.idempotencyKey).isEqualTo("so-sdd-$mandateId-UMR-2026-001-2026-07-13")
        assertThat(req.captured.type).isEqualTo("DEBIT")
        assertThat(req.captured.sourceAccountId).isEqualTo(accountId)
        assertThat(req.captured.amount).isEqualByComparingTo("2200.00")
        assertThat(req.captured.currencyCode).isEqualTo("EUR")
        assertThat(req.captured.rail).isEqualTo("SEPA_CT")
        assertThat(req.captured.instructionType).isEqualTo("DIRECT_DEBIT")
    }

    @Test
    fun `unreadable booking payload is removed before retry logging without changing retry identity`(): Unit =
        runBlocking {
            val poison = "synthetic-private-booking-payload"
            val response = mockk<Response>(relaxed = true)
            every { response.status } returns 201
            every { response.hasEntity() } returns true
            every { response.readEntity(TransactionResponse::class.java) } throws IllegalStateException(poison)
            val requests = mutableListOf<InitiateTransactionRequest>()
            every { transactionClient.initiateTransaction(capture(requests)) } returns Uni.createFrom().item(response)

            assertThatThrownBy { runBlocking { consumer.consume(collectionAuthorisedEvent()) } }
                .isInstanceOfSatisfying(TransactionCompletionUncertainException::class.java) {
                    assertThat(it.status).isEqualTo(201)
                    assertThat(it.cause).isNull()
                    assertThat(it.stackTraceToString()).doesNotContain(poison)
                }

            verify(exactly = EventRetry.DEFAULT_MAX_ATTEMPTS) { response.readEntity(TransactionResponse::class.java) }
            assertThat(requests).hasSize(EventRetry.DEFAULT_MAX_ATTEMPTS)
            assertThat(requests.map { it.idempotencyKey })
                .containsOnly("so-sdd-$mandateId-UMR-2026-001-2026-07-13")
        }

    @Test
    fun `a 409 from transaction-service is treated as an idempotent success, no error logged`(): Unit = runBlocking {
        every { transactionClient.initiateTransaction(any()) } returns
            Uni.createFrom().failure(WebApplicationException(409))

        // Must not throw — the poison-pill boundary swallows nothing here because 409 is a
        // recognized, non-exceptional outcome.
        consumer.consume(collectionAuthorisedEvent())

        verify(exactly = 1) { transactionClient.initiateTransaction(any()) }
    }

    /** What transaction-service answers when the key already holds a different request. */
    private fun keyReused(): Response {
        val response = mockk<Response>(relaxed = true)
        every { response.status } returns 409
        every { response.hasEntity() } returns true
        every { response.readEntity(java.io.InputStream::class.java) } answers {
            """{"traceId":"t","status":409,"code":"IDEMPOTENCY_KEY_REUSED","message":"m"}""".byteInputStream()
        }
        return response
    }

    @Test
    fun `a key holding a different request is not a debit - thrown for the dead letter queue`(): Unit = runBlocking {
        every { transactionClient.initiateTransaction(any()) } returns Uni.createFrom().item(keyReused())

        assertThatThrownBy { runBlocking { consumer.consume(collectionAuthorisedEvent()) } }
            .isInstanceOf(SddDebitFailedException::class.java)
    }

    @Test
    fun `a refusal (422) is retried and then rethrown so the connector dead-letters`(): Unit = runBlocking {
        // This test previously asserted the OPPOSITE — "handled without throwing (logged as a
        // failure)" — and passing was exactly the problem (#5698): returning normally ACKS the
        // message, so an authorised collection that never debited was indistinguishable from one
        // that did. R-transaction/return generation is not built (#1000), so the DLQ is the only
        // path by which a human learns the money did not move.
        every { transactionClient.initiateTransaction(any()) } returns
            Uni.createFrom().failure(WebApplicationException(422))

        assertThatThrownBy { runBlocking { consumer.consume(collectionAuthorisedEvent()) } }
            .isInstanceOf(SddDebitFailedException::class.java)
            .hasMessageContaining("did not move money")

        // Bounded, not unbounded: a permanently refusing rail must not pin the partition forever.
        verify(exactly = EventRetry.DEFAULT_MAX_ATTEMPTS) { transactionClient.initiateTransaction(any()) }
    }

    @Test
    fun `a 503 proves nothing - it is retried and rethrown untouched, never reported as a failed debit`(): Unit =
        runBlocking {
            every { transactionClient.initiateTransaction(any()) } returns
                Uni.createFrom().failure(WebApplicationException(503))

            assertThatThrownBy { runBlocking { consumer.consume(collectionAuthorisedEvent()) } }
                .isInstanceOfSatisfying(TransactionHttpException::class.java) {
                    assertThat(it.status).isEqualTo(503)
                }

            verify(exactly = EventRetry.DEFAULT_MAX_ATTEMPTS) { transactionClient.initiateTransaction(any()) }
        }

    @Test
    fun `an unreadable 201 is completion-uncertain - thrown for retry, never debited`(): Unit = runBlocking {
        val response = mockk<Response>(relaxed = true)
        every { response.status } returns 201
        every { response.hasEntity() } returns true
        every { response.readEntity(TransactionResponse::class.java) } throws IllegalStateException("garbled")
        every { transactionClient.initiateTransaction(any()) } returns Uni.createFrom().item(response)

        assertThatThrownBy { runBlocking { consumer.consume(collectionAuthorisedEvent()) } }.satisfies({ failure ->
            assertThat(
                generateSequence<Throwable>(failure) { it.cause.takeIf { c -> c !== it } }
                    .any { it is TransactionCompletionUncertainException },
            ).isTrue()
        })
    }

    @Test
    fun `a mandate lifecycle event (not collection-authorised) is ignored`(): Unit = runBlocking {
        consumer.consume(collectionAuthorisedEvent(eventType = "sdd.mandate.amended.v1"))

        verify(exactly = 0) { transactionClient.initiateTransaction(any()) }
    }

    @Test
    fun `a malformed payload is swallowed, not thrown`(): Unit = runBlocking {
        consumer.consume("{bad-json")

        verify(exactly = 0) { transactionClient.initiateTransaction(any()) }
    }

    @Test
    fun `amount scale is normalised to the currency's fraction digits`(): Unit = runBlocking {
        val req = slot<InitiateTransactionRequest>()
        every { transactionClient.initiateTransaction(capture(req)) } returns
            Uni.createFrom().item(created())

        consumer.consume(collectionAuthorisedEvent(amount = "2200.000000"))

        assertThat(req.captured.amount.scale()).isEqualTo(2)
        assertThat(req.captured.amount).isEqualByComparingTo("2200.00")
    }

    @Test
    fun `a tie in the dropped digits rounds half-up, never half-even`(): Unit = runBlocking {
        val req = slot<InitiateTransactionRequest>()
        every { transactionClient.initiateTransaction(capture(req)) } returns
            Uni.createFrom().item(created())

        consumer.consume(collectionAuthorisedEvent(amount = "10.125"))

        assertThat(req.captured.amount).isEqualTo(java.math.BigDecimal("10.13"))
    }
}
