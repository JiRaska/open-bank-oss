// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.application.port.out.CommandReservation
import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitReview
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FactoringEvent
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receipt
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.domain.model.invoiceKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

class FactoringServiceTest {
    private val store = InMemoryFactoringStore()
    private val service = FactoringService(store, Clock.systemUTC(), true)

    @Test
    fun `funds within limits and replays the exact idempotency key`() {
        val facility = service.createFacility(
            "seller-1",
            Money.czk("100000"),
            BigDecimal("0.8"),
            BigDecimal("0.01"),
            "facility-key",
            "alice",
        )
        assertEquals(
            facility,
            service.createFacility(
                "seller-1",
                Money.czk("100000"),
                BigDecimal("0.8"),
                BigDecimal("0.01"),
                "facility-key",
                "alice",
            ),
        )
        store.seedLimit("12345678", Money.czk("90000"))
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV-1",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "submit-key",
            "alice",
        )
        service.verify(invoice.id, "alice", "verify-key")
        service.approve(invoice.id, "bob", "approve-key")
        val funded = service.fund(invoice.id, "carol", "fund-key")

        assertEquals(ReceivableStatus.FUNDING_PENDING, funded.status)
        assertEquals(Money.czk("80000"), funded.fundedAmount)
        assertEquals(funded, service.fund(invoice.id, "carol", "fund-key"))
        assertEquals(1, store.events.count { it.type == "FUNDING_REQUESTED" })
        assertEquals(0, store.events.count { it.type == "RECEIVABLE_FUNDED" })
        assertThrows<FactoringConflictException> {
            service.createFacility(
                "seller-1",
                Money.czk("100000"),
                BigDecimal("0.8"),
                BigDecimal("0.01"),
                "different-facility-key",
                "alice",
            )
        }
        assertThrows<FactoringConflictException> {
            service.createFacility(
                "different",
                Money.czk("1"),
                BigDecimal("0.8"),
                BigDecimal("0.01"),
                "facility-key",
                "alice",
            )
        }
    }

    @Test
    fun `enforces one debtor limit across sellers and duplicate invoice identity`() {
        val first =
            service.createFacility("seller-1", Money.czk("200000"), BigDecimal("0.8"), BigDecimal.ZERO, "f1", "alice")
        val second =
            service.createFacility("seller-2", Money.czk("200000"), BigDecimal("0.8"), BigDecimal.ZERO, "f2", "alice")
        store.seedLimit("12345678", Money.czk("90000"))
        fundInvoice(first.id, "INV-1", "100000", "one")
        val other = service.submitReceivable(
            second.id,
            "12345678",
            "INV-1",
            Money.czk("50000"),
            LocalDate.parse("2027-01-31"),
            "two-submit",
            "alice",
        )
        service.verify(other.id, "alice", "two-verify")
        service.approve(other.id, "bob", "two-approve")
        assertThrows<FactoringConflictException> { service.fund(other.id, "carol", "two-fund") }
        assertThrows<FactoringConflictException> {
            service.submitReceivable(
                first.id,
                "12345678",
                "INV-1",
                Money.czk("50000"),
                LocalDate.parse("2027-01-31"),
                "duplicate",
                "alice",
            )
        }
        assertTrue(store.events.isNotEmpty())
    }

    @Test
    fun `keeps partial cash unallocated and supports credit note and recourse`() {
        val facility =
            service.createFacility("seller-1", Money.czk("100000"), BigDecimal("0.8"), BigDecimal.ZERO, "f", "alice")
        store.seedLimit("12345678", Money.czk("100000"))
        val invoice = fundInvoice(facility.id, "INV-1", "100000", "one")
        val receipt = service.receiveCash("bank-payment-1", Money.czk("30000"), "carol", "r")
        val allocation = service.allocateReceipt(receipt.id, invoice.id, "carol", "a")
        assertEquals(Money.czk("30000"), allocation.amount)
        service.completeFixtureAccounting(allocation.id)
        assertEquals(Money.ZERO, store.receipt(receipt.id)!!.unallocated)
        service.creditNote(invoice.id, Money.czk("10000"), "carol", "c")
        assertEquals(Money.czk("70000"), service.receivable(invoice.id).outstandingValue)
        completePending()
        assertEquals(Money.czk("60000"), service.receivable(invoice.id).outstandingValue)
        assertEquals(ReceivableStatus.RECOURSE_PENDING, service.recourse(invoice.id, "carol", "recourse").status)
        completePending()
        val recoursed = service.receivable(invoice.id)
        assertEquals(ReceivableStatus.RECOURSED, recoursed.status)
        assertEquals(Money.czk("60000"), recoursed.recourseAmount)
        assertEquals(Money.ZERO, recoursed.outstandingValue)
    }

    private fun completePending() {
        val operation = store.pendingAccounting().single()
        service.completeFixtureAccounting(operation.id, hasCustomerSide = operation.kind != AccountingKind.CREDIT_NOTE)
    }

    private fun fundInvoice(facilityId: String, invoiceNumber: String, amount: String, prefix: String): Receivable {
        val invoice = service.submitReceivable(
            facilityId,
            "12345678",
            invoiceNumber,
            Money.czk(amount),
            LocalDate.parse("2027-01-31"),
            "$prefix-submit",
            "alice",
        )
        service.verify(invoice.id, "alice", "$prefix-verify")
        service.approve(invoice.id, "bob", "$prefix-approve")
        service.fund(invoice.id, "carol", "$prefix-fund")
        service.completeFixtureAccounting(invoice.id)
        return service.receivable(invoice.id)
    }
}

class InMemoryFactoringStore : FactoringStore {
    val events = mutableListOf<FactoringEvent>()
    private val reviews = mutableMapOf<String, DebtorLimitReview>()
    private val facilities = mutableMapOf<String, Facility>()
    private val limits = mutableMapOf<String, DebtorLimit>()
    private val receivables = mutableMapOf<String, Receivable>()
    private val receipts = mutableMapOf<String, Receipt>()
    private val allocations = mutableMapOf<String, com.openbank.factoring.domain.model.Allocation>()
    private val commands = mutableMapOf<String, Pair<String, String?>>()
    private val accounting = mutableMapOf<String, AccountingOperation>()

    override fun facility(id: String) = facilities[id]
    override fun facilityBySeller(sellerId: String) = facilities.values.find { it.sellerId == sellerId }
    override fun saveFacility(facility: Facility) {
        facilities[facility.id] = facility
    }
    override fun debtorLimit(ico: String) = limits[ico]
    fun seedLimit(ico: String, amount: Money) {
        limits[ico] = DebtorLimit(ico, amount)
    }
    override fun lockDebtorLimit(ico: String) = debtorLimit(ico)
    override fun saveLimitReview(review: DebtorLimitReview) {
        reviews[review.id] = review
        if (review.status == DebtorLimitReviewStatus.APPROVED) {
            limits[review.debtorIco] = DebtorLimit(review.debtorIco, review.proposedLimit, review.baselineVersion + 1)
        }
    }
    override fun limitReview(id: String) = reviews[id]
    override fun lockLimitReview(id: String) = reviews[id]
    override fun pendingLimitReviews(now: Instant, limit: Int) =
        reviews.values.filter { it.proposal.isOpen(now) }.sortedBy { it.proposedAt }.take(limit)
    override fun receivable(id: String) = receivables[id]
    override fun receivableByInvoice(sellerId: String, debtorIco: String, invoiceNumber: String) =
        receivables.values.find {
            it.sellerId ==
                sellerId &&
                it.debtorIco == debtorIco &&
                invoiceKey(it.invoiceNumber) == invoiceKey(invoiceNumber)
        }
    override fun saveReceivable(receivable: Receivable) {
        receivables[receivable.id] = receivable
    }
    override fun activeOfDebtor(ico: String) = activeReceivables().filter { it.debtorIco == ico }
    override fun activeReceivables() = receivables.values.filter {
        it.status == ReceivableStatus.FUNDING_PENDING ||
            it.status == ReceivableStatus.FUNDED ||
            it.status == ReceivableStatus.RECOURSE_PENDING
    }
    override fun receipt(id: String) = receipts[id]
    override fun receiptByExternalId(externalId: String) = receipts.values.find { it.externalId == externalId }
    override fun saveReceipt(receipt: Receipt) {
        receipts[receipt.id] = receipt
    }
    override fun allocationsForReceipt(receiptId: String) = allocations.values.filter { it.receiptId == receiptId }
    override fun saveAllocation(allocation: com.openbank.factoring.domain.model.Allocation) {
        allocations[allocation.id] =
            allocation
    }
    override fun allocation(id: String) = allocations[id]
    override fun saveAccounting(operation: AccountingOperation) {
        accounting[operation.id] = operation
    }
    override fun accounting(id: String) = accounting[id]
    override fun lockAccounting(id: String) = accounting[id]
    override fun accountingFor(kind: String, aggregateId: String) =
        accounting.values.find { it.kind.name == kind && it.aggregateId == aggregateId }
    override fun hasUnfinishedAccounting(receivableId: String) =
        accounting.values.any { it.receivableId == receivableId && it.status != AccountingStatus.RECORDED }
    override fun pendingAccounting() = accounting.values.filter {
        it.status == com.openbank.factoring.domain.model.AccountingStatus.PENDING ||
            it.status == com.openbank.factoring.domain.model.AccountingStatus.POSTED
    }
    override fun allReceivables() = receivables.values.toList()
    override fun appendEvent(event: FactoringEvent) {
        events += event
    }
    override fun events(aggregateId: String) = events.filter { it.aggregateId == aggregateId }

    @Synchronized
    override fun beginCommand(key: String, fingerprint: String): CommandReservation {
        val current = commands[key] ?: run {
            commands[key] = fingerprint to null
            return CommandReservation(acquired = true)
        }
        if (current.first !=
            fingerprint
        ) {
            throw FactoringConflictException("Idempotency key was used for another request")
        }
        if (current.second == null) throw FactoringConflictException("An identical command is already in progress")
        return CommandReservation(acquired = false, resultRef = current.second)
    }

    @Synchronized
    override fun completeCommand(key: String, fingerprint: String, result: String) {
        check(commands[key]?.first == fingerprint)
        commands[key] = fingerprint to result
    }

    @Synchronized
    override fun abandonCommand(key: String, fingerprint: String) {
        if (commands[key] == (fingerprint to null)) commands.remove(key)
    }
}
