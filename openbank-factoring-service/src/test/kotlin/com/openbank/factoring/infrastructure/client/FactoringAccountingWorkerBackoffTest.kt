// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.application.port.out.FactoringWorkflowPort
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Money
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class FactoringAccountingWorkerBackoffTest {
    private val operation = AccountingOperation(
        "operation",
        AccountingKind.FUNDING,
        "receivable",
        "receivable",
        Money.czk("100"),
        "alice",
        LocalDate.parse("2026-12-18"),
        "transaction",
        "key",
    )
    private val store = mockk<FactoringStore> {
        every { tryLockAccountingDispatch() } returns true
        every { pendingAccounting() } returns listOf(operation)
    }
    private val workflow = mockk<FactoringWorkflowPort>(relaxed = true)
    private var now = Instant.parse("2026-12-18T08:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }
    private val worker = FactoringAccountingWorker(
        FactoringAccountingState(store, mockk()),
        workflow,
        mockk { every { enabled() } returns true },
        mockk(relaxed = true),
        clock,
    )

    @Test
    fun `an accepted signal is not repeated by the next run`(): Unit = runBlocking {
        repeat(2) { worker.run() }

        verify(exactly = 1) { workflow.accountingRequested(any(), any()) }
    }

    @Test
    fun `a failed signal is also backed off between dispatch runs`(): Unit = runBlocking {
        every { workflow.accountingRequested(any(), any()) } throws IllegalStateException("unavailable")

        repeat(2) { worker.run() }

        verify(exactly = 1) { workflow.accountingRequested(any(), any()) }
    }

    @Test
    fun `twenty oldest unavailable signals cannot starve the next operation`(): Unit = runBlocking {
        val blocked = List(20) { n -> operation.copy(id = "blocked-$n", receivableId = "blocked-receivable-$n") }
        val healthy = operation.copy(id = "healthy")
        every { store.pendingAccounting() } returns blocked + healthy
        every { workflow.accountingRequested(any(), any()) } answers {
            if (secondArg<String>() != healthy.id) throw IllegalStateException("workflow unavailable")
            Unit
        }

        repeat(3) {
            worker.run()
            now = now.plusSeconds(2)
        }

        blocked.forEach { verify(exactly = 2) { workflow.accountingRequested(it.receivableId, it.id) } }
        verify(exactly = 1) { workflow.accountingRequested(healthy.receivableId, healthy.id) }
    }
}
