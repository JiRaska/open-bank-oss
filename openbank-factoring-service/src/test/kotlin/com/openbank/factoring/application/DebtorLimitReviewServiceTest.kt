// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitDecision.APPROVE
import com.openbank.factoring.domain.model.DebtorLimitDecision.REJECT
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus.APPROVED
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus.EXPIRED
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus.PENDING
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus.REJECTED
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.libs.governance.StaffIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class DebtorLimitReviewServiceTest {
    private val store = InMemoryFactoringStore()
    private val clock = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC)
    private val service = DebtorLimitReviewService(store, clock)
    private val maker = StaffIdentity("maker", "person-1", true)
    private val checker = StaffIdentity("checker", "person-2", true)
    private val ico = "12345678"
    private val amount = Money.czk("1000")

    @Test
    fun `reject out of range keys and invalid staff identifiers before reserving a command`() {
        val maxKey = "k".repeat(256)
        assertThrows<IllegalArgumentException> { service.propose(ico, amount, maxKey + "x", maker) }
        assertThrows<IllegalArgumentException> {
            service.propose(ico, amount, maxKey, maker.copy(personId = "a\u0000b"))
        }
        val pending = service.propose(ico, amount, maxKey, maker)
        assertThrows<IllegalArgumentException> {
            service.decide(pending.id, APPROVE, "Checked", maxKey + "x", checker)
        }
        assertEquals(PENDING, service.get(pending.id).status)
        assertNull(store.debtorLimit(ico))
    }

    @Test
    fun `a former direct write cannot replay as a proposal or mutate the approved limit`() {
        val legacyHash = hash("DEBTOR_LIMIT", ico, amount, maker.account)
        store.seedLimit(ico, amount)
        store.beginCommand("old-key", legacyHash)
        store.completeCommand("old-key", legacyHash, "DEBTOR_LIMIT:$ico")
        assertThrows<FactoringConflictException> { service.propose(ico, amount, "old-key", maker) }
        assertTrue(service.pending().isEmpty())
        assertEquals(DebtorLimit(ico, amount, 1), store.debtorLimit(ico))
        assertTrue(store.events(ico).isEmpty())
    }

    @Test
    fun `creation and retry bind both staff identities and exactly one decision to the limit`() {
        val proposal = service.propose(ico, amount, "proposal", maker)
        assertNull(store.debtorLimit(ico))
        assertEquals(listOf(proposal), service.pending())
        assertEquals(proposal, service.propose(ico, amount, "proposal", maker))
        assertThrows<FactoringConflictException> { service.propose(ico, amount, "proposal", checker) }
        val approved = service.decide(proposal.id, APPROVE, "Checked", "decision", checker)
        assertEquals(APPROVED, approved.status)
        assertEquals(approved, service.decide(proposal.id, APPROVE, "Checked", "decision", checker))
        assertEquals(approved, service.propose(ico, amount, "proposal", maker))
        assertThrows<FactoringConflictException> {
            service.decide(proposal.id, APPROVE, "Checked", "decision", checker.copy(personId = "other-person"))
        }
        assertThrows<FactoringConflictException> {
            service.decide(proposal.id, APPROVE, "Checked", "decision", checker.copy(account = "other-account"))
        }
        assertThrows<IllegalArgumentException> {
            service.decide(proposal.id, APPROVE, "Checked", "decision", checker.copy(strongAuth = false))
        }
        assertEquals("Checked", service.get(proposal.id).reason)
        assertEquals(DebtorLimit(ico, amount, 1), store.debtorLimit(ico))
        assertEquals(listOf("maker", "checker"), store.events(ico).map { it.actor })
        assertTrue(service.pending().isEmpty())
        assertThrows<FactoringConflictException> { service.decide(proposal.id, REJECT, "Checked", "decision", checker) }
        assertThrows<FactoringConflictException> {
            service.decide(proposal.id, APPROVE, "Changed", "decision", checker)
        }
        assertThrows<FactoringConflictException> { service.decide(proposal.id, REJECT, "Changed", "other", checker) }
    }

    @Test
    fun `same person on another account cannot approve or reject and weak authentication fails closed`() {
        val id = service.propose(ico, amount, "proposal", maker).id
        listOf(maker, maker.copy(account = "other"), checker.copy(account = maker.account)).forEach {
            assertThrows<FactoringConflictException> { service.decide(id, APPROVE, "Checked", "decision", it) }
            assertThrows<FactoringConflictException> { service.decide(id, REJECT, "Checked", "decision", it) }
        }
        assertThrows<IllegalArgumentException> { service.propose(ico, amount, "p", maker.copy(personId = null)) }
        assertThrows<IllegalArgumentException> {
            service.decide(id, APPROVE, "ok", "d", checker.copy(strongAuth = false))
        }
        assertThrows<IllegalArgumentException> { service.decide(id, REJECT, " ", "d", checker) }
        assertNull(store.debtorLimit(ico))
        assertEquals(REJECTED, service.decide(id, REJECT, "Insufficient evidence", "decision", checker).status)
        assertNull(store.debtorLimit(ico))
        assertTrue(service.pending().isEmpty())
    }

    @Test
    fun `competing creation and subsequent ABA both invalidate old offers`() {
        val first = service.propose(ico, amount, "first", maker)
        val competitor = service.propose(ico, Money.czk("500"), "second", maker)
        service.decide(first.id, APPROVE, "Checked", "check-first", checker)
        assertThrows<FactoringConflictException> {
            service.decide(competitor.id, APPROVE, "Checked", "stale", checker)
        }
        val stale = service.propose(ico, Money.czk("700"), "third", maker)
        service.approveFixtureLimit(ico, Money.czk("500"), "lower", maker.account)
        service.approveFixtureLimit(ico, amount, "restore", maker.account)
        assertEquals(stale.baselineLimit, store.debtorLimit(ico)?.creditLimit)
        assertThrows<FactoringConflictException> {
            service.decide(stale.id, APPROVE, "Checked", "cannot-reuse", checker)
        }
        assertEquals(DebtorLimit(ico, amount, 3), store.debtorLimit(ico))
    }

    @Test
    fun `recheck pending advances across facilities net of collections at decision time`() {
        store.seedLimit(ico, amount)
        val proposal = service.propose(ico, Money.czk("799.99"), "proposal", maker)
        reserve("first", ReceivableStatus.FUNDING_PENDING, "0")
        reserve("second", ReceivableStatus.RECOURSE_PENDING, "200")
        assertThrows<FactoringConflictException> {
            service.decide(proposal.id, APPROVE, "Checked", "decision", checker)
        }
        assertEquals(PENDING, service.get(proposal.id).status)
        assertEquals(amount, store.debtorLimit(ico)?.creditLimit)
        service.approveFixtureLimit(ico, Money.czk("800"), "exact", maker.account)
        assertEquals(Money.czk("800"), store.debtorLimit(ico)?.creditLimit)
    }

    @Test
    fun `expiry is exclusive and recovery never silently renews it`() {
        val pending = service.propose(ico, amount, "proposal", maker)
        val tomorrow = DebtorLimitReviewService(store, Clock.offset(clock, Duration.ofDays(1)))
        assertEquals(EXPIRED, tomorrow.propose(ico, amount, "proposal", maker).status)
        assertTrue(tomorrow.pending().isEmpty())
        assertThrows<FactoringConflictException> {
            tomorrow.decide(pending.id, APPROVE, "Checked", "decision", checker)
        }
        assertNull(store.debtorLimit(ico))
    }

    private fun reserve(id: String, status: ReceivableStatus, collected: String) {
        store.saveReceivable(
            Receivable(
                id, id, id, ico, id, amount, LocalDate.parse("2026-06-30"),
                status = status,
                fundedAmount = Money.czk("500"),
                collectedAmount = Money.czk(collected),
            ),
        )
    }
}
