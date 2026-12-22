// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.ReceivableStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class FactoringAccountingTest {
    private val store = InMemoryFactoringStore()
    private val clock = Clock.fixed(Instant.parse("2026-07-01T23:30:00Z"), ZoneOffset.UTC)
    private val service = FactoringService(store, clock, true)

    @Test
    fun `accounting day and event timestamps come from the shared clock`() {
        val facility =
            service.createFacility("seller", Money.czk("100000"), BigDecimal("0.8"), BigDecimal.ZERO, "f", "alice")
        service.setDebtorLimit("12345678", Money.czk("100000"), "l", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV-CLOCK",
            Money.czk("100000"),
            LocalDate.parse("2026-07-31"),
            "s",
            "alice",
        )
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")

        service.fund(invoice.id, "bob", "fund")

        assertEquals(LocalDate.parse("2026-07-02"), store.accounting(invoice.id)?.entryDate)
        assertEquals(setOf(Instant.parse("2026-07-01T23:30:00Z")), store.events.map { it.occurredAt }.toSet())
    }

    @Test
    fun `funding is pending until its stable journal and record-only references are durable`() {
        val facility =
            service.createFacility("seller", Money.czk("100000"), BigDecimal("0.8"), BigDecimal("0.01"), "f", "alice")
        service.setDebtorLimit("12345678", Money.czk("100000"), "l", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV-1",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "s",
            "alice",
        )
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")

        val pending = service.fund(invoice.id, "carol", "fund")
        assertEquals(ReceivableStatus.FUNDING_PENDING, pending.status)
        assertEquals(AccountingStatus.PENDING, store.accountingFor("FUNDING", invoice.id)?.status)
        assertEquals("factoring:funding:${invoice.id}", store.accountingFor("FUNDING", invoice.id)?.idempotencyKey)
        assertNull(store.accountingFor("FUNDING", invoice.id)?.journalId)

        val journalId = UUID.randomUUID().toString()
        val transactionId = store.accountingFor("FUNDING", invoice.id)!!.transactionId
        service.journalPosted(invoice.id, journalId, transactionId)
        service.completeAccounting(invoice.id, journalId, transactionId)
        assertEquals(ReceivableStatus.FUNDED, service.receivable(invoice.id).status)
        assertEquals(journalId, service.receivable(invoice.id).fundingJournalId)
        assertEquals(transactionId, service.receivable(invoice.id).fundingRecordOnlyId)
        assertEquals(1, store.events.count { it.type == "RECEIVABLE_FUNDED" })
    }

    @Test
    fun `a failed accounting operation retries without changing its accounting identity`() {
        val facility =
            service.createFacility("seller", Money.czk("100000"), BigDecimal("0.8"), BigDecimal.ZERO, "f", "alice")
        service.setDebtorLimit("12345678", Money.czk("100000"), "l", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV-RETRY",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "s",
            "alice",
        )
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")
        service.fund(invoice.id, "carol", "fund")
        val journalId = UUID.randomUUID().toString()
        store.saveAccounting(
            store.accounting(invoice.id)!!.copy(
                status = AccountingStatus.FAILED,
                journalId = journalId,
                failure = "closed accounting day",
            ),
        )
        val before = store.accounting(invoice.id)!!

        val retried = service.retryAccounting(invoice.id, "operator", "retry-funding")

        assertEquals(AccountingStatus.PENDING, retried.status)
        assertEquals(before.id, retried.id)
        assertEquals(before.transactionId, retried.transactionId)
        assertEquals(before.idempotencyKey, retried.idempotencyKey)
        assertEquals(before.entryDate, retried.entryDate)
        assertEquals(journalId, retried.journalId)
        assertNull(retried.failure)
        assertEquals(
            1,
            store.events.count {
                it.type == "ACCOUNTING_RETRY_REQUESTED" && it.actor == "operator" && it.aggregateId == invoice.id
            },
        )
    }

    @Test
    fun `allocation remains pending and completes exactly once`() {
        val facility =
            service.createFacility("seller", Money.czk("100000"), BigDecimal("0.8"), BigDecimal.ZERO, "f", "alice")
        service.setDebtorLimit("12345678", Money.czk("100000"), "l", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV-2",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "s",
            "alice",
        )
        service.verify(invoice.id, "alice", "v")
        service.approve(invoice.id, "bob", "a")
        service.fund(invoice.id, "carol", "fund")
        service.completeFixtureAccounting(invoice.id)
        val receipt = service.receiveCash("payment", Money.czk("100000"), "carol", "r")
        val allocation = service.allocateReceipt(receipt.id, invoice.id, "carol", "alloc")
        assertEquals(AccountingStatus.PENDING, store.accounting(allocation.id)?.status)
        assertEquals(Money.czk("100000"), service.receipt(receipt.id).unallocated)

        val journalId = UUID.randomUUID().toString()
        val transactionId = requireNotNull(store.accounting(allocation.id)).transactionId
        service.journalPosted(allocation.id, journalId, transactionId)
        service.completeAccounting(allocation.id, journalId, transactionId)
        assertEquals(Money.ZERO, service.receipt(receipt.id).unallocated)
        assertEquals(ReceivableStatus.SETTLED, service.receivable(invoice.id).status)
        assertNotNull(store.accounting(allocation.id)?.journalId)
        assertEquals(AccountingKind.COLLECTION, store.accounting(allocation.id)?.kind)
    }
}
