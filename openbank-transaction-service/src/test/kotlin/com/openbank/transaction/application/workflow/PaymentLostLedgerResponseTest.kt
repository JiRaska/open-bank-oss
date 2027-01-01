// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.libs.domain.money.Money
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.BalanceCoverPort
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.saga.SagaState
import com.openbank.transaction.infrastructure.client.JournalResponse
import com.openbank.transaction.infrastructure.client.LedgerCallGuard
import com.openbank.transaction.infrastructure.client.LedgerRestClient
import com.openbank.transaction.infrastructure.persistence.repository.PaymentBookingProjection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowEnvironment
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The ledger commits the journal, but the answer never reaches this service. The real workflow, activities
 * and ledger guard run against a ledger that keeps its own journals, so "money moved" is read from the
 * ledger and not inferred from what the caller was told.
 */
class PaymentLostLedgerResponseTest {
    private val clock = Clock.fixed(Instant.parse("2026-06-28T10:00:00Z"), ZoneOffset.UTC)
    private val holdId = UUID.randomUUID()
    private val payment = payment()
    private val stored = AtomicReference(payment)
    private val events = CopyOnWriteArrayList<String>()
    private val journals = CopyOnWriteArrayList<JournalResponse>()
    private val lookups = AtomicInteger()

    private val cover = mockk<BalanceCoverPort>()
    private val ledger = mockk<LedgerRestClient>()
    private lateinit var env: TestWorkflowEnvironment

    @BeforeEach
    fun setUp() {
        val repository = mockk<TransactionRepository>()
        coEvery { repository.findById(payment.id) } answers { stored.get() }
        coEvery { repository.update(any(), any()) } answers {
            stored.set(firstArg())
            events += secondArg<OutboxMessage>().eventType.substringAfterLast('.')
            firstArg()
        }
        val publisher = mockk<TransactionEventPublisher>()
        every { publisher.completedPayload(any()) } returns "{}"
        every { publisher.failedPayload(any(), any()) } returns "{}"
        val bookings = mockk<PaymentBookingProjection>()
        coEvery { bookings.resolve(any()) } returns null
        coEvery { cover.placeHold(any(), any(), any(), any(), any(), any(), any()) } returns holdId
        coEvery { cover.releaseHold(any()) } returns Unit
        every { ledger.getJournalsOf(payment.id) } answers {
            lookups.incrementAndGet()
            Uni.createFrom().item(journals.toList())
        }

        env = TestWorkflowEnvironment.newInstance()
        val worker = env.newWorker(TASK_QUEUE)
        worker.registerWorkflowImplementationTypes(PaymentWorkflowImpl::class.java)
        worker.registerActivitiesImplementations(
            object : PaymentActivitiesImpl(repository, LedgerCallGuard(ledger), cover, publisher, clock, bookings) {
                override fun <T> runOnVertxContext(block: suspend () -> T): T = runBlocking { block() }
            },
        )
        env.start()
    }

    @AfterEach
    fun tearDown() = env.close()

    @Test
    fun `a journal the ledger committed completes the payment although every answer was lost`() {
        every { ledger.postJournal(any()) } answers {
            commitOnce()
            lost()
        }

        assertThat(pay()).isEqualTo(SagaState.COMPLETED)

        assertThat(journals).hasSize(1)
        assertThat(stored.get().status).isEqualTo(TransactionStatus.COMPLETED)
        assertThat(events).containsExactly("completed")
        // The ledger projection consumes the hold; releasing it here would reopen the overspend window.
        coVerify(exactly = 0) { cover.releaseHold(any()) }
    }

    @Test
    fun `a journal the ledger never committed fails the payment and releases the hold`() {
        every { ledger.postJournal(any()) } answers { lost() }

        assertThat(pay()).isEqualTo(SagaState.COMPENSATED)

        assertThat(stored.get().status).isEqualTo(TransactionStatus.FAILED)
        assertThat(events).containsExactly("failed")
        coVerify(exactly = 1) { cover.releaseHold(holdId) }
    }

    @Test
    fun `a payment stays open while the ledger cannot be asked and ends by its answer`() {
        every { ledger.postJournal(any()) } answers {
            commitOnce()
            lost()
        }
        every { ledger.getJournalsOf(payment.id) } answers {
            // Any terminal write or release made on a guess would be visible at the next question.
            assertThat(stored.get().status).isEqualTo(TransactionStatus.PENDING)
            coVerify(exactly = 0) { cover.releaseHold(any()) }
            if (lookups.incrementAndGet() <= UNREACHABLE_LOOKUPS) {
                Uni.createFrom().failure(IOException("ledger unreachable"))
            } else {
                Uni.createFrom().item(journals.toList())
            }
        }

        assertThat(pay()).isEqualTo(SagaState.COMPLETED)

        assertThat(lookups.get()).isEqualTo(UNREACHABLE_LOOKUPS + 1)
        assertThat(events).containsExactly("completed")
    }

    @Test
    fun `a journal that lands after the first empty answer still completes the payment`() {
        every { ledger.postJournal(any()) } answers { lost() }
        every { ledger.getJournalsOf(payment.id) } answers {
            val seen = journals.toList()
            if (lookups.incrementAndGet() == 1) commitOnce()
            Uni.createFrom().item(seen)
        }

        assertThat(pay()).isEqualTo(SagaState.COMPLETED)

        assertThat(events).containsExactly("completed")
        coVerify(exactly = 0) { cover.releaseHold(any()) }
    }

    @Test
    fun `a journal already reversed in the ledger fails the payment, the reversal entry is not a posting`() {
        every { ledger.postJournal(any()) } answers { lost() }
        // The ledger stores a reversal as its own POSTED entry of the same transaction.
        journals += JournalResponse(UUID.randomUUID(), payment.id, "POSTED")
        journals += JournalResponse(UUID.randomUUID(), payment.id, "REVERSED")

        assertThat(pay()).isEqualTo(SagaState.COMPENSATED)

        assertThat(stored.get().status).isEqualTo(TransactionStatus.FAILED)
        coVerify(exactly = 1) { cover.releaseHold(holdId) }
    }

    @Test
    fun `a payment whose hold failed never asks the ledger`() {
        coEvery { cover.placeHold(any(), any(), any(), any(), any(), any(), any()) } throws IOException("down")

        assertThat(pay()).isEqualTo(SagaState.COMPENSATED)

        assertThat(lookups.get()).isZero()
        assertThat(events).containsExactly("failed")
    }

    private fun commitOnce() {
        if (journals.isEmpty()) journals += JournalResponse(UUID.randomUUID(), payment.id, "POSTED")
    }

    private fun lost(): Uni<JournalResponse> = Uni.createFrom().failure(IOException("response lost"))

    private fun pay(): SagaState = env.workflowClient.newWorkflowStub(
        PaymentWorkflow::class.java,
        WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("payment-${payment.id}").build(),
    ).execute(payment.id)

    private fun payment() = Transaction(
        id = UUID.randomUUID(),
        referenceNumber = "TXN202606280001",
        type = TransactionType.TRANSFER,
        sourceAccountId = UUID.randomUUID(),
        targetAccountId = UUID.randomUUID(),
        amount = Money.of(BigDecimal("100.00"), "CZK"),
        fxRate = null,
        baseAmount = Money.of(BigDecimal("100.00"), "CZK"),
        status = TransactionStatus.PENDING,
        description = "lost ledger response",
        valueDate = LocalDate.of(2026, 6, 28),
        bookingDate = LocalDate.of(2026, 6, 28),
        initiatedAt = clock.instant(),
        completedAt = null,
        failedAt = null,
        failureReason = null,
        idempotencyKey = "idem-lost-response",
        version = 0L,
    )

    private companion object {
        const val TASK_QUEUE = "lost-ledger-response"
        const val UNREACHABLE_LOOKUPS = 25
    }
}
