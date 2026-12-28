// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.domain.model.AssignmentCase
import com.openbank.factoring.domain.model.AssignmentDecision
import com.openbank.factoring.domain.model.AssignmentEvidence
import com.openbank.factoring.domain.model.AssignmentVote
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.governance.StaffIdentity
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class AssignmentIssuerTest {
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val id = UUID.randomUUID()
    private val maker = StaffIdentity("operator", UUID.randomUUID().toString(), true)
    private val checker = StaffIdentity("risk", UUID.randomUUID().toString(), true)
    private val scope = AssignmentCase(
        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        1L, "a".repeat(64), "b".repeat(64), now.plusSeconds(60),
    )
    private val roster = listOf(UUID.randomUUID(), UUID.randomUUID())
    private val current = AssignmentEvidence(scope, roster, UUID.randomUUID(), scope.expiresAt)
    private var live: AssignmentEvidence? = current
    private var stored: AssignmentDecision? = null
    private var checkRepresentation: (AssignmentEvidence) -> Boolean = { true }
    private var enabled = true
    private val register = object : AssignmentRegister {
        override fun pending(id: UUID) = stored?.takeIf { it.review.id == id.toString() }
        override fun executed(ceremony: UUID) = stored?.takeIf { it.review.action.scope.ceremony == ceremony }
        override fun insertIfCurrent(draft: AssignmentDecision): Boolean {
            if (stored != null) return false
            stored = draft
            return true
        }

        override fun finishOnce(prior: AssignmentDecision, result: AssignmentDecision): Boolean {
            if (stored !== prior) return false
            stored = result
            return true
        }
    }

    private fun issuer(at: Instant = now) = AssignmentIssuer(
        LiveAssignmentCase { live },
        AssignmentRepresentation { checkRepresentation(it) },
        register,
        Clock.fixed(at, ZoneOffset.UTC),
        AssignmentDeskPolicy { staff, operation, target ->
            enabled &&
                target == scope.ceremony &&
                (operation == BankAssignmentAction.PROPOSE || staff.account != "read-only")
        },
    )

    @Test
    fun `a revoked right or another agreement never yields evidence`(): Unit = runBlocking {
        val bank = issuer()
        val mutable = roster.toMutableList()
        live = AssignmentEvidence(scope, mutable, current.delegationRevision, current.validUntil)
        bank.propose(id, scope.ceremony, maker)
        mutable.reverse()
        assertNull(bank.forDelegation(scope))
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        val issued = requireNotNull(bank.forDelegation(scope))
        assertEquals(id, issued.decisionId)
        assertEquals(roster, issued.evidence.signers)
        assertNull(bank.forDelegation(scope.copy(ceremony = UUID.randomUUID())))
        assertNull(bank.forDelegation(scope.copy(authorityRevision = UUID.randomUUID())))
        assertNull(bank.forDelegation(scope.copy(partyEvidence = UUID.randomUUID())))
        assertNull(bank.forDelegation(scope.copy(agreementBinding = "d".repeat(64))))
        checkRepresentation = { false }
        assertNull(bank.forDelegation(scope))
        checkRepresentation = { true }
        stored = null
        assertNull(bank.forDelegation(scope))
    }

    @Test
    fun `only the two separate bank decisions create the invoice specific right`(): Unit = runBlocking {
        val bank = issuer()
        assertNull(bank.retainedFor(scope))
        bank.propose(id, scope.ceremony, maker)
        assertNull(bank.retainedFor(scope))
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        assertEquals(id.toString(), bank.retainedFor(scope)?.review?.id)
        assertNull(bank.retainedFor(scope.copy(document = UUID.randomUUID())))
        assertNull(bank.retainedFor(scope.copy(business = UUID.randomUUID())))
        assertNull(bank.retainedFor(scope.copy(offer = UUID.randomUUID())))
        assertNull(bank.retainedFor(scope.copy(originalSha256 = "c".repeat(64))))
        assertNull(issuer(scope.expiresAt).retainedFor(scope))
        checkRepresentation = { false }
        assertNull(bank.retainedFor(scope))
    }

    @Test
    fun `people behind aliases signers and stale officer sessions cannot decide`() {
        runBlocking { issuer().propose(id, scope.ceremony, maker) }
        val invalid = listOf(
            maker.copy(account = "other-login"),
            checker.copy(account = maker.account),
            checker.copy(personId = null),
            checker.copy(personId = roster.first().toString()),
            checker.copy(account = "read-only"),
            checker.copy(account = "service-account-assignment"),
            checker.copy(strongAuth = false),
        )
        invalid.forEach { actor ->
            assertThrows(RuntimeException::class.java) {
                runBlocking { issuer().decide(id, AssignmentVote.ACCEPT, actor) }
            }
            assertEquals(ProposalState.PROPOSED, stored?.review?.state)
        }
    }

    @Test
    fun `the signer cannot propose even with a bank role`() {
        for (officer in listOf(maker.copy(personId = roster.first().toString()), maker.copy(strongAuth = false))) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { issuer().propose(id, scope.ceremony, officer) }
            }
        }
        assertNull(stored)
    }

    @Test
    fun `delegation and the product record are rechecked before authorization`(): Unit = runBlocking {
        val bank = issuer()
        bank.propose(id, scope.ceremony, maker)
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        checkRepresentation = {
            live = AssignmentEvidence(
                scope.copy(evidenceVersion = 2L),
                roster,
                current.delegationRevision,
                current.validUntil,
            )
            true
        }
        assertNull(bank.retainedFor(scope))
        live = current
        checkRepresentation = {
            stored = null
            true
        }
        assertNull(bank.retainedFor(scope))
    }

    @Test
    fun `a different signing order or a change of mandate must return to the maker`() {
        runBlocking { issuer().propose(id, scope.ceremony, maker) }
        val replaced = listOf(
            AssignmentEvidence(scope, roster.reversed(), current.delegationRevision, current.validUntil),
            AssignmentEvidence(scope, roster, UUID.randomUUID(), current.validUntil),
            AssignmentEvidence(
                scope.copy(facility = UUID.randomUUID()),
                roster,
                current.delegationRevision,
                current.validUntil,
            ),
        )
        for (snapshot in replaced) {
            live = snapshot
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { issuer().decide(id, AssignmentVote.ACCEPT, checker) }
            }
        }
        assertEquals(ProposalState.PROPOSED, stored?.review?.state)
    }

    @Test
    fun `withdrawn KYB cannot prevent refusal or reopen that case`(): Unit = runBlocking {
        val bank = issuer()
        bank.propose(id, scope.ceremony, maker)
        checkRepresentation = { false }
        assertEquals(ProposalState.REJECTED, bank.decide(id, AssignmentVote.DECLINE, checker).review.state)
        checkRepresentation = { true }
        assertNull(bank.retainedFor(scope))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { bank.decide(id, AssignmentVote.ACCEPT, checker) }
        }
    }

    @Test
    fun `expired evidence and a lost action permission prevent committing the vote`() {
        runBlocking { issuer().propose(id, scope.ceremony, maker) }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { issuer(scope.expiresAt).decide(id, AssignmentVote.ACCEPT, checker) }
        }
        checkRepresentation = {
            enabled = false
            true
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { issuer().decide(id, AssignmentVote.ACCEPT, checker) }
        }
        assertEquals(ProposalState.PROPOSED, stored?.review?.state)
    }
}
