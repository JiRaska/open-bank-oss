// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.standingorder.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.standingorder.application.port.`in`.CreateStandingOrderCommand
import com.openbank.standingorder.application.port.out.StandingOrderRepository
import com.openbank.standingorder.domain.model.Frequency
import com.openbank.standingorder.domain.model.PaymentType
import com.openbank.standingorder.domain.model.StandingOrder
import com.openbank.standingorder.domain.model.StandingOrderStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class StandingOrderServiceTest {

    private val repo: StandingOrderRepository = mockk()
    private val mapper = ObjectMapper().registerModule(JavaTimeModule())
    private val service = StandingOrderService(repo, Clock.fixed(FIXED_NOW, java.time.ZoneOffset.UTC), mapper)

    @Test
    fun `create() is idempotent`(): Unit = runBlocking {
        val existing = standingOrder()
        val cmd = createCommand()
        coEvery { repo.findByIdempotencyKey(cmd.idempotencyKey) } returns existing

        val result = service.create(cmd)

        assertThat(result).isEqualTo(existing)
        coVerify(exactly = 0) { repo.save(any()) }
    }

    @Test
    fun `pause() saves with PAUSED status`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000101")
        val order = standingOrder(id = id, status = StandingOrderStatus.ACTIVE)
        coEvery { repo.findById(id) } returns order
        val saved = slot<StandingOrder>()
        coEvery { repo.save(capture(saved)) } answers { saved.captured }

        val result = service.pause(id, "operator-1")

        assertThat(result.status).isEqualTo(StandingOrderStatus.PAUSED)
        assertThat(saved.captured.status).isEqualTo(StandingOrderStatus.PAUSED)
        coVerify(exactly = 1) { repo.save(any()) }
    }

    @Test
    fun `cancel() saves with CANCELLED status`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000102")
        val order = standingOrder(id = id, status = StandingOrderStatus.ACTIVE)
        coEvery { repo.findById(id) } returns order
        val saved = slot<StandingOrder>()
        coEvery { repo.save(capture(saved)) } answers { saved.captured }

        val result = service.cancel(id, "operator-1")

        assertThat(result.status).isEqualTo(StandingOrderStatus.CANCELLED)
        assertThat(saved.captured.status).isEqualTo(StandingOrderStatus.CANCELLED)
        coVerify(exactly = 1) { repo.save(any()) }
    }

    @Test
    fun `executeOrders() reports no work when nothing is due`(): Unit = runBlocking {
        coEvery { repo.findDueForExecution(any()) } returns emptyList()

        val result = service.executeOrders(LocalDate.of(2026, 6, 26))

        assertThat(result.scheduled).isZero()
        assertThat(result.failed).isZero()
        coVerify(exactly = 0) { repo.saveWithExecution(any(), any()) }
    }

    @Test
    fun `executeOrders() persists execution and outbox event for each due order`(): Unit = runBlocking {
        val order = standingOrder(
            status = StandingOrderStatus.ACTIVE,
            nextExecutionDate = LocalDate.of(2026, 6, 26),
        )
        coEvery { repo.findDueForExecution(any()) } returns listOf(order)
        val savedOrder = slot<StandingOrder>()
        val savedMsg = slot<OutboxMessage>()
        coEvery { repo.saveWithExecution(capture(savedOrder), capture(savedMsg)) } answers { savedOrder.captured }

        val result = service.executeOrders(LocalDate.of(2026, 6, 26))

        assertThat(result.scheduled).isEqualTo(1)
        assertThat(result.failed).isZero()
        assertThat(savedOrder.captured.executionCount).isEqualTo(order.executionCount + 1)
        assertThat(savedMsg.captured.eventType).isEqualTo(StandingOrderService.EVENT_STANDING_ORDER_DUE)
        coVerify(exactly = 1) { repo.saveWithExecution(any(), any()) }
    }

    @Test
    fun `recordFailure() increments failureCount and saves`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000501")
        val order = standingOrder(id = id, status = StandingOrderStatus.ACTIVE)
        coEvery { repo.findById(id) } returns order
        val saved = slot<StandingOrder>()
        coEvery { repo.save(capture(saved)) } answers { saved.captured }

        val result = service.recordFailure(id)

        assertThat(result.failureCount).isEqualTo(1)
        assertThat(result.status).isEqualTo(StandingOrderStatus.ACTIVE)
    }

    @Test
    fun `recordFailure() transitions to FAILED and emits outbox event after 3 failures`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000502")
        val order = standingOrder(id = id, status = StandingOrderStatus.ACTIVE, failureCount = 2)
        coEvery { repo.findById(id) } returns order
        val savedOrder = slot<StandingOrder>()
        coEvery { repo.saveWithExecution(capture(savedOrder), any()) } answers { savedOrder.captured }

        val result = service.recordFailure(id)

        assertThat(result.failureCount).isEqualTo(3)
        assertThat(result.status).isEqualTo(StandingOrderStatus.FAILED)
        coVerify(exactly = 1) { repo.saveWithExecution(any(), any()) }
    }

    @Test
    fun `confirmExecution() resets failureCount to zero`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000503")
        val order = standingOrder(id = id, status = StandingOrderStatus.ACTIVE, failureCount = 2)
        coEvery { repo.findById(id) } returns order
        val saved = slot<StandingOrder>()
        coEvery { repo.save(capture(saved)) } answers { saved.captured }

        val result = service.confirmExecution(id)

        assertThat(result.failureCount).isEqualTo(0)
        coVerify(exactly = 1) { repo.save(any()) }
    }

    @Test
    fun `confirmExecution() is a no-op when failureCount is already 0 on a recurring order`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000504")
        val order = standingOrder(id = id, status = StandingOrderStatus.ACTIVE, failureCount = 0)
        coEvery { repo.findById(id) } returns order

        val result = service.confirmExecution(id)

        assertThat(result.failureCount).isEqualTo(0)
        coVerify(exactly = 0) { repo.save(any()) }
    }

    @Test
    fun `confirmExecution() completes a ONCE order even when failureCount is 0`(): Unit = runBlocking {
        // #12839: the failureCount == 0 fast-path returned before the domain's ONCE-completion,
        // so a ONCE order that succeeded on its first execution stayed ACTIVE forever and was
        // re-picked by every daily sweep (executionCount inflating, duplicate due events).
        val id = UUID.fromString("00000000-0000-0000-0000-000000000505")
        val order = standingOrder(
            id = id,
            status = StandingOrderStatus.ACTIVE,
            failureCount = 0,
            frequency = Frequency.ONCE,
        )
        coEvery { repo.findById(id) } returns order
        val saved = slot<StandingOrder>()
        coEvery { repo.save(capture(saved)) } answers { saved.captured }

        val result = service.confirmExecution(id)

        assertThat(result.status).isEqualTo(StandingOrderStatus.COMPLETED)
        assertThat(result.failureCount).isEqualTo(0)
        coVerify(exactly = 1) { repo.save(any()) }
    }

    @Test
    fun `confirmExecution() completes a ONCE order that failed before succeeding on retry`(): Unit = runBlocking {
        // A ONCE order declines twice, then its replayed execution confirms: confirmExecution
        // must both reset the failure counter AND complete the order — one domain call does both.
        val id = UUID.fromString("00000000-0000-0000-0000-000000000506")
        val order = standingOrder(
            id = id,
            status = StandingOrderStatus.ACTIVE,
            failureCount = 2,
            frequency = Frequency.ONCE,
        )
        coEvery { repo.findById(id) } returns order
        val saved = slot<StandingOrder>()
        coEvery { repo.save(capture(saved)) } answers { saved.captured }

        val result = service.confirmExecution(id)

        assertThat(result.status).isEqualTo(StandingOrderStatus.COMPLETED)
        assertThat(result.failureCount).isEqualTo(0)
    }

    @Test
    fun `executeOrders() skips failing orders and continues processing remaining ones`(): Unit = runBlocking {
        val order1 = standingOrder(
            id = UUID.fromString("00000000-0000-0000-0000-000000000401"),
            nextExecutionDate = LocalDate.of(2026, 6, 26),
        )
        val order2 = standingOrder(
            id = UUID.fromString("00000000-0000-0000-0000-000000000402"),
            nextExecutionDate = LocalDate.of(2026, 6, 26),
        )
        coEvery { repo.findDueForExecution(any()) } returns listOf(order1, order2)
        coEvery { repo.saveWithExecution(match { it.id == order1.id }, any()) } throws RuntimeException("db error")
        coEvery { repo.saveWithExecution(match { it.id == order2.id }, any()) } answers { firstArg() }

        val result = service.executeOrders(LocalDate.of(2026, 6, 26))

        assertThat(result.scheduled).isEqualTo(1)
        assertThat(result.failed).isEqualTo(1)
        coVerify(exactly = 2) { repo.saveWithExecution(any(), any()) }
    }

    @Test
    fun `executeOrders reports failure when no due order could be scheduled`(): Unit = runBlocking {
        coEvery { repo.findDueForExecution(any()) } returns listOf(standingOrder())
        coEvery { repo.saveWithExecution(any(), any()) } throws IllegalStateException("db error")

        val result = service.executeOrders(LocalDate.of(2026, 6, 26))

        assertThat(result.scheduled).isZero()
        assertThat(result.failed).isEqualTo(1)
    }

    @Test
    fun `executeOrders propagates cancellation without scheduling the next order`(): Unit = runBlocking {
        val first = standingOrder(id = UUID.fromString("00000000-0000-0000-0000-000000000401"))
        val second = standingOrder(id = UUID.fromString("00000000-0000-0000-0000-000000000402"))
        val cancelled = CancellationException("sweep cancelled")
        coEvery { repo.findDueForExecution(any()) } returns listOf(first, second)
        coEvery { repo.saveWithExecution(match { it.id == first.id }, any()) } throws cancelled

        val failure = runCatching { service.executeOrders(LocalDate.of(2026, 6, 26)) }.exceptionOrNull()

        assertThat(failure).isSameAs(cancelled)
        coVerify(exactly = 1) { repo.saveWithExecution(any(), any()) }
    }

    private fun createCommand() = CreateStandingOrderCommand(
        idempotencyKey = "idem-1",
        partyId = UUID.fromString("00000000-0000-0000-0000-000000000201"),
        debitAccountId = UUID.fromString("00000000-0000-0000-0000-000000000202"),
        debtorIban = "DE89370400440532013001",
        debtorName = "Debtor",
        creditorIban = "DE89370400440532013000",
        creditorName = "Creditor",
        creditorBic = "DEUTDEFF",
        amountMinorUnits = 2500L,
        currency = "EUR",
        frequency = Frequency.MONTHLY,
        paymentType = PaymentType.SEPA_CREDIT,
        remittanceInfo = "Rent",
        startDate = LocalDate.of(2026, 2, 1),
        endDate = LocalDate.of(2026, 12, 31),
    )

    private fun standingOrder(
        id: UUID = UUID.fromString("00000000-0000-0000-0000-000000000301"),
        status: StandingOrderStatus = StandingOrderStatus.ACTIVE,
        nextExecutionDate: LocalDate = LocalDate.of(2026, 2, 1),
        failureCount: Int = 0,
        frequency: Frequency = Frequency.MONTHLY,
    ) = StandingOrder(
        id = id,
        idempotencyKey = "idem-existing",
        partyId = UUID.fromString("00000000-0000-0000-0000-000000000302"),
        debitAccountId = UUID.fromString("00000000-0000-0000-0000-000000000303"),
        debtorIban = "DE89370400440532013001",
        debtorName = "Debtor",
        creditorIban = "DE89370400440532013000",
        creditorName = "Creditor",
        creditorBic = "DEUTDEFF",
        amountMinorUnits = 2500L,
        currency = "EUR",
        frequency = frequency,
        paymentType = PaymentType.SEPA_CREDIT,
        remittanceInfo = "Rent",
        startDate = LocalDate.of(2026, 2, 1),
        endDate = LocalDate.of(2026, 12, 31),
        nextExecutionDate = nextExecutionDate,
        lastExecutionDate = null,
        executionCount = 0,
        failureCount = failureCount,
        status = status,
        createdAt = FIXED_NOW,
        updatedAt = FIXED_NOW,
    )

    companion object {
        val FIXED_NOW: Instant = Instant.parse("2026-01-15T10:15:30Z")
    }
}
