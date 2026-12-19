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
import java.time.LocalDate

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
    private val worker = FactoringAccountingWorker(
        FactoringAccountingState(store, mockk()),
        workflow,
        mockk { every { enabled() } returns true },
        mockk(relaxed = true),
    )

    @Test
    fun `an accepted signal is not repeated by the next run`(): Unit = runBlocking {
        repeat(2) { worker.run() }

        verify(exactly = 1) { workflow.accountingRequested(any(), any()) }
    }

    @Test
    fun `a signal that failed is repeated by the next run`(): Unit = runBlocking {
        every { workflow.accountingRequested(any(), any()) } throws IllegalStateException("unavailable")

        repeat(2) { worker.run() }

        verify(exactly = 2) { workflow.accountingRequested(any(), any()) }
    }
}
