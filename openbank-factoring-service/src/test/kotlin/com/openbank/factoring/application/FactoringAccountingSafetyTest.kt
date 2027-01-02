// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.domain.model.invoiceKey
import com.openbank.factoring.infrastructure.client.FactoringJournalFactory
import com.openbank.factoring.infrastructure.client.FactoringJournalLine
import com.openbank.factoring.infrastructure.client.FactoringLedgerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** Nothing may reach the ledger that factoring could later fail to complete, and every balance must end at zero. */
class FactoringAccountingSafetyTest {
    private val store = InMemoryFactoringStore()
    private val service = FactoringService(store, Clock.systemUTC(), true)
    private val config = FactoringLedgerConfig(
        receivable = UUID.randomUUID(),
        feeIncome = UUID.randomUUID(),
        depositControl = UUID.randomUUID(),
        reservePayable = UUID.randomUUID(),
        sellerAccount = UUID.randomUUID(),
        debtorAccount = UUID.randomUUID(),
        systemActor = UUID.randomUUID(),
    )
    private val balances = mutableMapOf<String, BigDecimal>()

    @Test
    fun `cash for an unfunded invoice queues no posting`() {
        val invoice = submit()
        val receipt = service.receiveCash("pay", Money.czk("100000"), "carol", "r")

        assertThrows<FactoringConflictException> { service.allocateReceipt(receipt.id, invoice.id, "carol", "a") }

        assertTrue(store.pendingAccounting().isEmpty())
    }

    @Test
    fun `allocation refuses stale confirmation and retries preserve the confirmed amount`() {
        val invoice = funded()
        val receipt = service.receiveCash("pay", Money.czk("40000"), "carol", "r")

        assertThrows<FactoringConflictException> {
            service.allocateReceipt(receipt.id, invoice.id, "carol", "stale", Money.czk("50000"))
        }
        assertTrue(store.allocationsForReceipt(receipt.id).isEmpty())
        assertTrue(store.pendingAccounting().isEmpty())

        val allocation = service.allocateReceipt(receipt.id, invoice.id, "carol", "confirmed", Money.czk("40000"))
        assertEquals(Money.czk("40000"), allocation.amount)
        assertEquals(
            allocation,
            service.allocateReceipt(receipt.id, invoice.id, "carol", "confirmed", Money.czk("40000")),
        )
        assertThrows<FactoringConflictException> {
            service.allocateReceipt(receipt.id, invoice.id, "carol", "confirmed", Money.czk("30000"))
        }
        assertEquals(1, store.pendingAccounting().size)
    }

    @Test
    fun `a second receipt waits until the first posting is finished`() {
        val invoice = funded()
        val receipts = listOf("1", "2").map { service.receiveCash("pay$it", Money.czk("100000"), "carol", "r$it") }
        service.allocateReceipt(receipts[0].id, invoice.id, "carol", "a1")

        assertThrows<FactoringConflictException> {
            service.allocateReceipt(receipts[1].id, invoice.id, "carol", "a2")
        }
        assertThrows<FactoringConflictException> { service.creditNote(invoice.id, Money.czk("1"), "carol", "c") }
        assertThrows<FactoringConflictException> { service.recourse(invoice.id, "carol", "rec") }
        assertEquals(1, store.pendingAccounting().size)
    }

    @Test
    fun `a paid invoice releases the reserve to the seller`() {
        val invoice = funded()
        collect(invoice, "100000")

        assertEquals(ReceivableStatus.SETTLED, service.receivable(invoice.id).status)
        assertEquals(AccountingKind.RESERVE_RELEASE, store.pendingAccounting().single().kind)
        post()
        assertLedger(seller = "99000", debtor = "-100000", fee = "1000")
        assertTrue(store.pendingAccounting().isEmpty())
    }

    @Test
    fun `a credit note comes out of the reserve`() {
        val invoice = funded()
        service.creditNote(invoice.id, Money.czk("10000"), "carol", "c")
        post()
        collect(invoice, "90000")
        post()
        assertLedger(seller = "89000", debtor = "-90000", fee = "1000")
    }

    @Test
    fun `a credit note that closes the invoice also releases the reserve`() {
        val invoice = funded()
        collect(invoice, "95000")
        service.creditNote(invoice.id, Money.czk("5000"), "carol", "c")
        post()
        assertEquals(ReceivableStatus.SETTLED, service.receivable(invoice.id).status)
        post()
        assertLedger(seller = "94000", debtor = "-95000", fee = "1000")
    }

    @Test
    fun `a credit note above the reserve is refused before anything is posted`() {
        val invoice = funded()
        assertThrows<FactoringConflictException> {
            service.creditNote(invoice.id, Money.czk("19000.01"), "carol", "c")
        }
        assertTrue(store.pendingAccounting().isEmpty())
    }

    @Test
    fun `recourse takes back the advance and the fee`() {
        val invoice = funded()
        service.recourse(invoice.id, "carol", "rec")
        post()
        assertLedger(seller = "-1000", debtor = "0", fee = "1000")
        assertTrue(store.pendingAccounting().isEmpty())
    }

    @Test
    fun `recourse pays the seller when the debtor already covered advance and fee`() {
        val invoice = funded()
        collect(invoice, "90000")
        service.recourse(invoice.id, "carol", "rec")
        post()
        assertLedger(seller = "89000", debtor = "-90000", fee = "1000")
    }

    @Test
    fun `recourse is refused before posting while its accounting is not enabled`() {
        val invoice = funded()
        val closed = FactoringService(store, Clock.systemUTC(), false)
        assertThrows<FactoringConflictException> { closed.recourse(invoice.id, "carol", "rec") }
        assertTrue(store.pendingAccounting().isEmpty())
        assertEquals(ReceivableStatus.FUNDED, service.receivable(invoice.id).status)
    }

    @Test
    fun `a pending recourse stays in exposure and in dilution`() {
        val invoice = funded()
        service.creditNote(invoice.id, Money.czk("10000"), "carol", "c")
        post()
        service.recourse(invoice.id, "carol", "rec")
        assertEquals(listOf(invoice.id), store.activeReceivables().map { it.id })
        assertEquals(0, BigDecimal("0.1").compareTo(service.dilution(invoice.facilityId)))
    }

    @Test
    fun `a late failure or posting cannot reopen a finished operation`() {
        val invoice = funded()
        val funding = requireNotNull(service.accounting(invoice.id))
        service.failAccounting(invoice.id, "late")
        assertThrows<FactoringConflictException> {
            service.journalPosted(invoice.id, UUID.randomUUID().toString(), funding.transactionId)
        }
        assertEquals(funding, service.accounting(invoice.id))
    }

    @Test
    fun `a failure is visible in the event trail`() {
        val invoice = funded()
        service.creditNote(invoice.id, Money.czk("1"), "carol", "c")
        service.failAccounting(store.pendingAccounting().single().id, "closed day")
        assertTrue(store.events.last().run { type == "ACCOUNTING_FAILED" && details.endsWith("reason=closed day") })
    }

    @Test
    fun `a collection cannot finish without its customer record`() {
        val invoice = funded()
        val receipt = service.receiveCash("pay", Money.czk("40000"), "carol", "r")
        val allocation = service.allocateReceipt(receipt.id, invoice.id, "carol", "allocate")
        val journalId = UUID.randomUUID().toString()
        val operation = requireNotNull(service.accounting(allocation.id))
        service.journalPosted(allocation.id, journalId, operation.transactionId)
        assertThrows<FactoringConflictException> { service.completeAccounting(allocation.id, journalId, null) }
        assertEquals(Money.ZERO, service.receivable(invoice.id).collectedAmount)
    }

    @Test
    fun `completing the same operation twice changes nothing`() {
        val invoice = funded()
        val receipt = service.receiveCash("pay", Money.czk("40000"), "carol", "r")
        val allocation = service.allocateReceipt(receipt.id, invoice.id, "carol", "allocate")
        val journalId = UUID.randomUUID().toString()
        val operation = requireNotNull(service.accounting(allocation.id))
        service.journalPosted(allocation.id, journalId, operation.transactionId)
        repeat(2) { service.completeAccounting(allocation.id, journalId, operation.transactionId) }
        assertEquals(Money.czk("40000"), service.receivable(invoice.id).collectedAmount)
        assertEquals(Money.czk("40000"), service.receipt(receipt.id).allocatedAmount)
    }

    @Test
    fun `completion requires exact durable journal and record proofs and cannot reopen a stopped allocation`() {
        val invoice = funded()
        val receipt = service.receiveCash("pay", Money.czk("40000"), "carol", "r")
        val allocation = service.allocateReceipt(receipt.id, invoice.id, "carol", "allocate")
        val operation = requireNotNull(service.accounting(allocation.id))
        val journal = UUID.randomUUID().toString()

        assertThrows<FactoringConflictException> {
            service.completeAccounting(operation.id, journal, operation.transactionId)
        }
        service.journalPosted(operation.id, journal, operation.transactionId)
        assertThrows<FactoringConflictException> {
            service.completeAccounting(operation.id, UUID.randomUUID().toString(), operation.transactionId)
        }
        assertThrows<FactoringConflictException> {
            service.completeAccounting(operation.id, journal, UUID.randomUUID().toString())
        }
        service.failAccounting(operation.id, "projection unknown")
        val stopped = service.accounting(operation.id)
        assertThrows<FactoringConflictException> {
            service.completeAccounting(operation.id, journal, operation.transactionId)
        }
        assertEquals(stopped, service.accounting(operation.id))
        assertEquals(Money.ZERO, service.receivable(invoice.id).collectedAmount)
        assertEquals(Money.ZERO, service.receipt(receipt.id).allocatedAmount)

        service.retryAccounting(operation.id, "operator", "retry-after-reconcile")
        service.completeAccounting(operation.id, journal, operation.transactionId)
        assertEquals(Money.czk("40000"), service.receivable(invoice.id).collectedAmount)
        assertEquals(Money.czk("40000"), service.receipt(receipt.id).allocatedAmount)
        assertThrows<FactoringConflictException> {
            service.completeAccounting(operation.id, journal, UUID.randomUUID().toString())
        }
        assertEquals(Money.czk("40000"), service.receipt(receipt.id).allocatedAmount)
    }

    @Test
    fun `a reserve funded before the reserve payable is never debited from it`() {
        val invoice = fundedBeforeTheReservePayable()

        assertThrows<FactoringConflictException> { service.creditNote(invoice.id, Money.czk("1"), "carol", "c") }
        assertThrows<FactoringConflictException> { service.recourse(invoice.id, "carol", "rec") }

        assertTrue(store.pendingAccounting().isEmpty())
        assertEquals(ReceivableStatus.FUNDED, service.receivable(invoice.id).status)
    }

    @Test
    fun `a journal id stored by the previous version does not mark the reserve as payable`() {
        val invoice = submit()
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")
        service.fund(invoice.id, "carol", "fund")
        val funding = requireNotNull(service.accounting(invoice.id))
        val oldJournal = UUID.randomUUID().toString()
        store.saveAccounting(funding.copy(status = AccountingStatus.POSTED, journalId = oldJournal))

        service.journalPosted(funding.id, oldJournal, funding.transactionId)

        assertFalse(service.receivable(invoice.id).reserveOnPayable)
    }

    @Test
    fun `one invoice has one key however it is written`() {
        listOf("inv 1", "INV/1", " Inv-1 ", "INV1").forEach { assertEquals(invoiceKey("INV-1"), invoiceKey(it)) }
        assertNotEquals(invoiceKey("1/23"), invoiceKey("12/3"))
        assertNotEquals(invoiceKey("INV-1"), invoiceKey("INV-01"))
    }

    @Test
    fun `events name the person who acted and not the seller`() {
        val invoice = submit()
        val created = store.events.filter { it.type in setOf("FACILITY_CREATED", "RECEIVABLE_SUBMITTED") }
        assertEquals(listOf("alice", "alice"), created.map { it.actor })
        assertFalse(created.any { it.actor == invoice.sellerId })
    }

    private fun submit(): Receivable {
        val facility = service.createFacility(
            "seller",
            Money.czk("100000"),
            BigDecimal("0.8"),
            BigDecimal("0.01"),
            "f",
            "alice",
        )
        store.seedLimit("12345678", Money.czk("100000"))
        return service.submitReceivable(
            facility.id,
            "12345678",
            "INV-1",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "s",
            "alice",
        )
    }

    private fun funded(): Receivable {
        val invoice = submit()
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")
        service.fund(invoice.id, "carol", "fund")
        post()
        return service.receivable(invoice.id)
    }

    private fun fundedBeforeTheReservePayable(): Receivable {
        val invoice = funded()
        assertTrue(invoice.reserveOnPayable)
        store.saveReceivable(invoice.copy(reserveOnPayable = false))
        return service.receivable(invoice.id)
    }

    private fun collect(invoice: Receivable, amount: String) {
        val receipt = service.receiveCash("pay-$amount", Money.czk(amount), "carol", "r-$amount")
        service.allocateReceipt(receipt.id, invoice.id, "carol", "a-$amount")
        post()
    }

    /** Plays the ledger: books the one waiting operation's real journal, then completes it. */
    private fun post() {
        val operation: AccountingOperation = store.pendingAccounting().single()
        val receivable = service.receivable(operation.receivableId)
        val facility = requireNotNull(store.facility(receivable.facilityId))
        val journal = FactoringJournalFactory.journal(operation, receivable, facility, config)
        journal.lines.forEach { line ->
            assertEquals(line.glAccountId == config.depositControl, line.subAccountId != null)
            val signed = if (line.side == "CREDIT") line.amount else line.amount.negate()
            balances.merge(accountName(line), signed, BigDecimal::add)
        }
        service.completeFixtureAccounting(operation.id, hasCustomerSide = journal.lines.any { it.subAccountId != null })
    }

    private fun accountName(line: FactoringJournalLine) = when {
        line.glAccountId == config.receivable -> "receivable"
        line.glAccountId == config.feeIncome -> "fee"
        line.subAccountId == config.sellerAccount -> "seller"
        line.subAccountId == config.debtorAccount -> "debtor"
        line.glAccountId == config.reservePayable -> "reserve"
        else -> error("Unclassified journal leg")
    }

    private fun assertLedger(seller: String, debtor: String, fee: String) {
        val expected =
            mapOf("seller" to seller, "debtor" to debtor, "fee" to fee, "reserve" to "0", "receivable" to "0")
        expected.forEach { (account, amount) ->
            val actual = balances[account] ?: BigDecimal.ZERO
            assertEquals(0, BigDecimal(amount).compareTo(actual), "$account should be $amount but is $actual")
        }
    }
}
