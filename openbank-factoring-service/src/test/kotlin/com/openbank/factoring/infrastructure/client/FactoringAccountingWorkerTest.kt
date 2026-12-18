// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.InMemoryFactoringStore
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.ReceivableStatus
import io.smallrye.mutiny.Uni
import io.temporal.failure.ApplicationFailure
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class FactoringAccountingWorkerTest {
    private val store = InMemoryFactoringStore()
    private val service = FactoringService(store, Clock.systemUTC(), true)
    private val journalId = UUID.randomUUID()
    private val ledgerCalls = AtomicInteger()
    private val recordCalls = AtomicInteger()
    private val config = FactoringAccountingConfiguration(
        true,
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
    )

    @Test
    fun `posted operation replays only record-only without a second ledger post`() {
        val operation = approvedFunding()
        store.saveAccounting(operation.copy(status = AccountingStatus.POSTED, journalId = journalId.toString()))

        val activities = activities()
        assertEquals(journalId.toString(), activities.postJournal(operation.id))
        activities.recordJournal(operation.id, journalId.toString())

        assertEquals(0, ledgerCalls.get())
        assertEquals(1, recordCalls.get())
        assertEquals(AccountingStatus.RECORDED, store.accounting(operation.id)?.status)
        assertEquals(journalId.toString(), service.receivable(operation.id).fundingJournalId)
    }

    @Test
    fun `unknown ledger outcome stays pending and never calls record-only`() {
        val operation = approvedFunding()

        assertThrows(ProcessingException::class.java) {
            activities(ledgerFailure = ProcessingException("timeout")).postJournal(operation.id)
        }

        assertEquals(1, ledgerCalls.get())
        assertEquals(0, recordCalls.get())
        assertEquals(AccountingStatus.PENDING, store.accounting(operation.id)?.status)
        assertNull(service.receivable(operation.id).fundingJournalId)
    }

    @Test
    fun `deterministic ledger refusal is failed and never calls record-only`() {
        val operation = approvedFunding()

        val error = assertThrows(ApplicationFailure::class.java) {
            activities(ledgerFailure = WebApplicationException(422)).postJournal(operation.id)
        }

        assertEquals("FactoringAccountingRefused", error.type)
        assertEquals(1, ledgerCalls.get())
        assertEquals(0, recordCalls.get())
        assertEquals(AccountingStatus.FAILED, store.accounting(operation.id)?.status)
        assertEquals("LEDGER_REFUSED:422", store.accounting(operation.id)?.failure)
        assertNull(service.receivable(operation.id).fundingJournalId)
    }

    @Test
    fun `record-only outage preserves posted journal for restart recovery`() {
        val operation = approvedFunding()

        val posted = activities(
            recordFailure = ProcessingException("transaction unavailable"),
        ).postJournal(operation.id)
        assertThrows(ProcessingException::class.java) {
            activities(
                recordFailure = ProcessingException("transaction unavailable"),
            ).recordJournal(operation.id, posted)
        }

        val recovered = store.accounting(operation.id)!!
        assertEquals(AccountingStatus.POSTED, recovered.status)
        assertEquals(journalId.toString(), recovered.journalId)
        assertEquals(1, ledgerCalls.get())
        assertEquals(1, recordCalls.get())

        val retry = activities()
        assertEquals(journalId.toString(), retry.postJournal(operation.id))
        retry.recordJournal(operation.id, journalId.toString())
        assertEquals(1, ledgerCalls.get())
        assertEquals(2, recordCalls.get())
        assertEquals(AccountingStatus.RECORDED, store.accounting(operation.id)?.status)
    }

    @Test
    fun `a refused record-only call keeps its journal and the retry finishes that same journal`() {
        val operation = approvedFunding()
        val refusing = activities(recordFailure = WebApplicationException(422))
        val posted = refusing.postJournal(operation.id)
        assertThrows(ApplicationFailure::class.java) { refusing.recordJournal(operation.id, posted) }
        assertEquals(AccountingStatus.FAILED, store.accounting(operation.id)?.status)
        assertEquals(journalId.toString(), store.accounting(operation.id)?.journalId)

        service.retryAccounting(operation.id, "operator", "retry")
        val retry = activities()
        retry.recordJournal(operation.id, retry.postJournal(operation.id))

        assertEquals(1, ledgerCalls.get())
        assertEquals(AccountingStatus.RECORDED, store.accounting(operation.id)?.status)
    }

    @Test
    fun `a credit note posts a journal but has no customer side to record`() {
        val funding = approvedFunding()
        activities().run { recordJournal(funding.id, postJournal(funding.id)) }
        service.creditNote(funding.receivableId, Money.czk("1000"), "carol", "credit")
        val credit = store.pendingAccounting().single()

        activities().run { recordJournal(credit.id, postJournal(credit.id)) }

        assertEquals(2, ledgerCalls.get())
        assertEquals(1, recordCalls.get())
        assertEquals(AccountingStatus.RECORDED, store.accounting(credit.id)?.status)
        assertEquals(Money.czk("1000"), service.receivable(funding.receivableId).creditedAmount)
    }

    @Test
    fun `a completion that breaks our own rules stops for an operator`() {
        val operation = approvedFunding()
        val journal = activities().postJournal(operation.id)
        store.saveReceivable(service.receivable(operation.receivableId).copy(status = ReceivableStatus.SETTLED))
        assertThrows(ApplicationFailure::class.java) { activities().recordJournal(operation.id, journal) }
        assertEquals(AccountingStatus.FAILED, store.accounting(operation.id)?.status)
    }

    private fun approvedFunding(): AccountingOperation {
        val facility =
            service.createFacility("seller", Money.czk("100000"), BigDecimal("0.8"), BigDecimal.ZERO, "f", "alice")
        service.setDebtorLimit("12345678", Money.czk("100000"), "l", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "s",
            "alice",
        )
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")
        service.fund(invoice.id, "carol", "fund")
        return store.accounting(invoice.id)!!
    }

    private fun activities(
        ledgerFailure: Exception? = null,
        recordFailure: Exception? = null,
    ): FactoringAccountingActivitiesImpl {
        val ledger = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(FactoringLedgerClient::class.java)) {
                _,
                _,
                args,
            ->
            ledgerCalls.incrementAndGet()
            if (ledgerFailure != null) {
                Uni.createFrom().failure(ledgerFailure)
            } else {
                val request = args[0] as FactoringJournalRequest
                Uni.createFrom().item(FactoringJournalResponse(journalId, request.transactionId, "POSTED"))
            }
        } as FactoringLedgerClient
        val transactions = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(FactoringRecordOnlyClient::class.java),
        ) { _, _, args ->
            recordCalls.incrementAndGet()
            if (recordFailure != null) {
                Uni.createFrom().failure(recordFailure)
            } else {
                val request = args[0] as RecordOnlyRequest
                Uni.createFrom().item(RecordOnlyResponse(request.transactionId, request.journalId, "COMPLETED"))
            }
        } as FactoringRecordOnlyClient
        return FactoringAccountingActivitiesImpl(FactoringAccountingState(store, service), ledger, transactions, config)
    }
}
