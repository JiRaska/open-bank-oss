// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.InMemoryFactoringStore
import com.openbank.factoring.domain.model.AccountingKind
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
import org.junit.jupiter.api.Assertions.assertTrue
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
    private val committedLedgerTransactions = mutableSetOf<UUID>()
    private val recordCalls = AtomicInteger()
    private val config = FactoringAccountingConfiguration(
        true,
        UUID.randomUUID().toString(),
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
    fun `a final refusal after a lost committed response stops for reconciliation without proving nonposting`() {
        val operation = approvedFunding()

        assertThrows(ProcessingException::class.java) {
            activities(
                ledgerFailure = ProcessingException("response timed out"),
                ledgerCommitBeforeFailure = true,
            ).postJournal(operation.id)
        }
        assertEquals(AccountingStatus.PENDING, store.accounting(operation.id)?.status)
        assertNull(store.accounting(operation.id)?.journalId)
        assertEquals(setOf(UUID.fromString(operation.transactionId)), committedLedgerTransactions)

        val error = assertThrows(ApplicationFailure::class.java) {
            activities(ledgerFailure = WebApplicationException(403)).postJournal(operation.id)
        }

        assertTrue(error.isNonRetryable)
        assertEquals(AccountingStatus.FAILED, store.accounting(operation.id)?.status)
        assertEquals("LEDGER_REFUSED:403", store.accounting(operation.id)?.failure)
        assertNull(store.accounting(operation.id)?.journalId)
        assertEquals(setOf(UUID.fromString(operation.transactionId)), committedLedgerTransactions)
        assertEquals(2, ledgerCalls.get())
        assertEquals(0, recordCalls.get())
        assertEquals(ReceivableStatus.FUNDING_PENDING, service.receivable(operation.receivableId).status)
    }

    @Test
    fun `stale activities cannot reopen a failed operation without a journal`() {
        val operation = approvedFunding()
        service.failAccounting(operation.id, "refused")
        assertStopped(operation.id)
    }

    @Test
    fun `stale activities cannot project a failed operation even when it has a posted journal`() {
        val operation = approvedFunding()
        service.journalPosted(operation.id, journalId.toString(), operation.transactionId)
        service.failAccounting(operation.id, "projection refused")
        assertStopped(operation.id)
    }

    private fun assertStopped(operationId: String) {
        val stopped = requireNotNull(store.accounting(operationId))
        val activities = activities()
        val posting = assertThrows(ApplicationFailure::class.java) { activities.postJournal(operationId) }
        val projection = assertThrows(ApplicationFailure::class.java) {
            activities.recordJournal(operationId, journalId.toString())
        }

        listOf(posting, projection).forEach {
            assertEquals("FactoringAccountingRefused", it.type)
            assertTrue(it.isNonRetryable)
        }
        assertEquals(stopped, store.accounting(operationId))
        assertEquals(AccountingStatus.FAILED, store.accounting(operationId)?.status)
        assertEquals(0, ledgerCalls.get())
        assertEquals(0, recordCalls.get())
    }

    @Test
    fun `late ledger success preserves its proof but a failed operation needs explicit retry to project`() {
        val operation = approvedFunding()
        val late = activities(onLedgerSuccess = { service.failAccounting(operation.id, "operator hold") })

        val error = assertThrows(ApplicationFailure::class.java) { late.postJournal(operation.id) }
        assertTrue(error.isNonRetryable)
        val stopped = requireNotNull(store.accounting(operation.id))
        assertEquals(AccountingStatus.FAILED, stopped.status)
        assertEquals("operator hold", stopped.failure)
        assertEquals(journalId.toString(), stopped.journalId)
        assertEquals(1, ledgerCalls.get())
        assertEquals(0, recordCalls.get())
        assertThrows(ApplicationFailure::class.java) { late.recordJournal(operation.id, journalId.toString()) }
        assertEquals(stopped, store.accounting(operation.id))
        assertEquals(0, recordCalls.get())

        service.retryAccounting(operation.id, "operator", "reconciled-retry")
        val retry = activities()
        retry.recordJournal(operation.id, retry.postJournal(operation.id))
        assertEquals(1, ledgerCalls.get())
        assertEquals(1, recordCalls.get())
        assertEquals(AccountingStatus.RECORDED, store.accounting(operation.id)?.status)
    }

    @Test
    fun `late record-only success cannot complete an operation stopped during the call`() {
        val operation = approvedFunding()
        val posted = activities().postJournal(operation.id)
        val late = activities(onRecordSuccess = { service.failAccounting(operation.id, "operator hold") })

        val error = assertThrows(ApplicationFailure::class.java) { late.recordJournal(operation.id, posted) }
        assertTrue(error.isNonRetryable)
        val stopped = requireNotNull(store.accounting(operation.id))
        assertEquals(AccountingStatus.FAILED, stopped.status)
        assertEquals("operator hold", stopped.failure)
        assertEquals(posted, stopped.journalId)
        assertNull(stopped.recordOnlyId)
        assertEquals(ReceivableStatus.FUNDING_PENDING, service.receivable(operation.receivableId).status)
        assertEquals(1, recordCalls.get())
    }

    @Test
    fun `record-only response must identify the exact transaction as well as the journal`() {
        val operation = approvedFunding()
        val wrongResponse = activities(recordResponseId = UUID.randomUUID())
        val posted = wrongResponse.postJournal(operation.id)

        assertThrows(IllegalArgumentException::class.java) { wrongResponse.recordJournal(operation.id, posted) }

        assertEquals(AccountingStatus.POSTED, store.accounting(operation.id)?.status)
        assertEquals(journalId.toString(), store.accounting(operation.id)?.journalId)
        assertNull(store.accounting(operation.id)?.recordOnlyId)
        assertEquals(ReceivableStatus.FUNDING_PENDING, service.receivable(operation.receivableId).status)
        assertEquals(1, recordCalls.get())

        activities().recordJournal(operation.id, posted)
        assertEquals(operation.transactionId, store.accounting(operation.id)?.recordOnlyId)
        assertEquals(AccountingStatus.RECORDED, store.accounting(operation.id)?.status)
    }

    @Test
    fun `projection without a matching durable journal proof does not contact transaction service`() {
        val operation = approvedFunding()
        val activities = activities()
        val absent = assertThrows(ApplicationFailure::class.java) {
            activities.recordJournal(operation.id, journalId.toString())
        }
        assertTrue(absent.isNonRetryable)
        assertEquals(AccountingStatus.PENDING, store.accounting(operation.id)?.status)

        val posted = activities.postJournal(operation.id)
        val mismatch = assertThrows(ApplicationFailure::class.java) {
            activities.recordJournal(operation.id, UUID.randomUUID().toString())
        }
        assertTrue(mismatch.isNonRetryable)
        assertEquals(AccountingStatus.POSTED, store.accounting(operation.id)?.status)
        assertEquals(posted, store.accounting(operation.id)?.journalId)
        assertEquals(0, recordCalls.get())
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

    @Test
    fun `queued reserve release of a receivable funded on deposit control stops without a ledger call`() {
        val funding = approvedFunding()
        activities().run { recordJournal(funding.id, postJournal(funding.id)) }
        store.saveReceivable(service.receivable(funding.receivableId).copy(reserveOnPayable = false))
        val receipt = service.receiveCash("pay", Money.czk("100000"), "carol", "r")
        val collection = service.allocateReceipt(receipt.id, funding.receivableId, "carol", "allocate")
        // Collection does not touch the reserve, so it still completes and queues the release.
        activities().run { recordJournal(collection.id, postJournal(collection.id)) }
        val release = store.pendingAccounting().single()
        assertEquals(AccountingKind.RESERVE_RELEASE, release.kind)
        val callsBefore = ledgerCalls.get()

        val error = assertThrows(ApplicationFailure::class.java) { activities().postJournal(release.id) }

        assertTrue(error.isNonRetryable)
        assertEquals(callsBefore, ledgerCalls.get())
        assertEquals(AccountingStatus.FAILED, store.accounting(release.id)?.status)
        assertTrue(requireNotNull(store.accounting(release.id)?.failure).contains("reclassification"))
    }

    @Test
    fun `a journal the previous version posted still gets its customer record`() {
        val funding = approvedFunding()
        store.saveAccounting(funding.copy(status = AccountingStatus.POSTED, journalId = journalId.toString()))

        activities().run { recordJournal(funding.id, postJournal(funding.id)) }

        assertEquals(0, ledgerCalls.get())
        assertEquals(AccountingStatus.RECORDED, store.accounting(funding.id)?.status)
        assertEquals(false, service.receivable(funding.receivableId).reserveOnPayable)
    }

    private fun approvedFunding(): AccountingOperation {
        val facility =
            service.createFacility("seller", Money.czk("100000"), BigDecimal("0.8"), BigDecimal.ZERO, "f", "alice")
        store.seedLimit("12345678", Money.czk("100000"))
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
        ledgerCommitBeforeFailure: Boolean = false,
        onLedgerSuccess: (() -> Unit)? = null,
        recordResponseId: UUID? = null,
        onRecordSuccess: (() -> Unit)? = null,
    ): FactoringAccountingActivitiesImpl {
        val ledger = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(FactoringLedgerClient::class.java)) {
                _,
                _,
                args,
            ->
            ledgerCalls.incrementAndGet()
            val request = args[0] as FactoringJournalRequest
            if (ledgerFailure != null) {
                if (ledgerCommitBeforeFailure) committedLedgerTransactions.add(request.transactionId)
                Uni.createFrom().failure(ledgerFailure)
            } else {
                committedLedgerTransactions.add(request.transactionId)
                onLedgerSuccess?.invoke()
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
                onRecordSuccess?.invoke()
                Uni.createFrom().item(
                    RecordOnlyResponse(recordResponseId ?: request.transactionId, request.journalId, "COMPLETED"),
                )
            }
        } as FactoringRecordOnlyClient
        return FactoringAccountingActivitiesImpl(FactoringAccountingState(store, service), ledger, transactions, config)
    }
}
