// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.AssignmentIssuer
import com.openbank.factoring.application.AssignmentRepresentation
import com.openbank.factoring.application.LiveAssignmentCase
import com.openbank.factoring.domain.model.AssignmentCase
import com.openbank.factoring.domain.model.AssignmentDecision
import com.openbank.factoring.domain.model.AssignmentEvidence
import com.openbank.factoring.domain.model.AssignmentVote
import com.openbank.factoring.infrastructure.rest.FactoringPostgresResource
import com.openbank.libs.governance.MakerCheckerViolation
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.governance.StaffIdentity
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcAssignmentRegisterIT {
    private companion object {
        const val REVOKE = "UPDATE factoring_assignment_reviews SET revoked_at = clock_timestamp(), " +
            "revoked_by = 'withdrawer', revoker_id = gen_random_uuid(), " +
            "revocation_reason = 'SIGNER_WITHDRAWN' WHERE id = ?"
    }

    @Inject
    lateinit var dataSource: DataSource

    private val maker = StaffIdentity("operator", UUID.randomUUID().toString(), true)
    private val checker = StaffIdentity("risk", UUID.randomUUID().toString(), true)
    private val otherMaker = StaffIdentity("second-operator", UUID.randomUUID().toString(), true)
    private val alias = maker.copy(account = "other-desk")
    private lateinit var policy: OpaAssignmentDeskPolicy
    private lateinit var register: JdbcAssignmentRegister
    private lateinit var bank: AssignmentIssuer
    private lateinit var scope: AssignmentCase
    private lateinit var evidence: AssignmentEvidence
    private lateinit var id: UUID
    private lateinit var now: Instant

    @BeforeAll
    fun openPolicy() {
        policy = OpaAssignmentDeskPolicy(
            mapOf(
                maker to "ROLE_OPERATOR",
                otherMaker to "ROLE_OPERATOR",
                checker to "ROLE_CREDIT_RISK",
                alias to "ROLE_CREDIT_RISK",
            ),
        )
    }

    @AfterAll
    fun closePolicy() {
        if (::policy.isInitialized) policy.close()
    }

    @BeforeEach
    fun arrange() {
        id = UUID.randomUUID()
        now = Instant.now().minusSeconds(10).truncatedTo(ChronoUnit.MICROS)
        scope = AssignmentCase(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            1L, "a".repeat(64), UUID.randomUUID().toString().replace("-", "").repeat(2), now.plusSeconds(600),
        )
        evidence = AssignmentEvidence(
            scope,
            listOf(UUID.randomUUID(), UUID.randomUUID()),
            UUID.randomUUID(),
            scope.expiresAt,
        )
        register = JdbcAssignmentRegister(dataSource)
        bank = AssignmentIssuer(
            LiveAssignmentCase { ceremony -> evidence.takeIf { it.scope.ceremony == ceremony } },
            AssignmentRepresentation { true },
            register,
            Clock.fixed(now, ZoneOffset.UTC),
            policy,
        )
        execute(
            "INSERT INTO factoring_facilities (id, seller_id, credit_limit, advance_rate, fee_rate, created_at) " +
                "VALUES (?, ?, 1000, 0.8, 0.01, CURRENT_TIMESTAMP)",
            scope.facility.toString(),
            scope.business.toString(),
        )
        execute(
            "INSERT INTO factoring_party_links " +
                "(party_id, facility_id, evidence_id, evidence_version, verified_at, valid_until) " +
                "VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP - INTERVAL '1 hour', CURRENT_TIMESTAMP + INTERVAL '1 hour')",
            scope.business,
            scope.facility.toString(),
            scope.partyEvidence,
            scope.evidenceVersion,
        )
    }

    @Test
    fun `only distinct authorized officers can issue the retained case and revocation ends it`(): Unit = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { bank.propose(id, scope.ceremony, checker) }
        }
        assertNull(register.pending(id))
        bank.propose(id, scope.ceremony, maker)
        assertTrue(evidence.sameAs(checkNotNull(register.pending(id)).review.action))
        assertNull(bank.forDelegation(scope))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { bank.decide(id, AssignmentVote.ACCEPT, maker) }
        }
        assertThrows(MakerCheckerViolation::class.java) {
            runBlocking { bank.decide(id, AssignmentVote.ACCEPT, alias) }
        }
        assertEquals(ProposalState.PROPOSED, register.pending(id)?.review?.state)
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        val issued = checkNotNull(bank.forDelegation(scope))
        assertEquals(id, issued.decisionId)
        assertTrue(evidence.sameAs(issued.evidence))
        assertNull(bank.forDelegation(scope.copy(document = UUID.randomUUID())))
        execute(REVOKE, id)
        assertNull(bank.forDelegation(scope))
    }

    @Test
    fun `changed party evidence prevents approval while allowing a final refusal`(): Unit = runBlocking {
        bank.propose(id, scope.ceremony, maker)
        advanceVersion()
        val conflict = assertThrows(SQLException::class.java) {
            runBlocking { bank.decide(id, AssignmentVote.ACCEPT, checker) }
        }
        assertEquals("23514", conflict.sqlState)
        assertEquals(ProposalState.PROPOSED, register.pending(id)?.review?.state)
        bank.decide(id, AssignmentVote.DECLINE, checker)
        assertNull(register.pending(id))
        assertNull(bank.forDelegation(scope))
    }

    @Test
    fun `replacement of the attestation withdraws an executed decision`(): Unit = runBlocking {
        bank.propose(id, scope.ceremony, maker)
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        checkNotNull(bank.forDelegation(scope))
        advanceVersion()
        assertNull(bank.forDelegation(scope))
    }

    @Test
    fun `two concurrent votes on the same pending row have one winner`() {
        val prior = runBlocking { bank.propose(id, scope.ceremony, maker) }
        assertFalse(register.insertIfCurrent(prior))
        val barrier = CyclicBarrier(2)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val attempts = AssignmentVote.entries.map { vote ->
                workers.submit<Boolean> {
                    val resolution = prior.decide(vote, checker, now, evidence)
                    barrier.await(10, TimeUnit.SECONDS)
                    register.finishOnce(prior, resolution)
                }
            }
            assertEquals(1, attempts.count { it.get(30, TimeUnit.SECONDS) })
            assertNull(register.pending(id))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `one checker can approve another makers case but not their own concurrent case under an alias`() {
        val otherId = UUID.randomUUID()
        val other = scope.copy(
            request = UUID.randomUUID(),
            offer = UUID.randomUUID(),
            ceremony = UUID.randomUUID(),
            document = UUID.randomUUID(),
            authorityRevision = UUID.randomUUID(),
            agreementBinding = UUID.randomUUID().toString().replace("-", "").repeat(2),
        )
        val sibling = AssignmentEvidence(other, evidence.signers, evidence.delegationRevision, evidence.validUntil)
        val cases = mapOf(scope.ceremony to evidence, other.ceremony to sibling)
        val barrier = CyclicBarrier(2)

        // Each ACCEPT has read its own pending row and passed the first OPA check before either can finish.
        fun desk(representation: AssignmentRepresentation) = AssignmentIssuer(
            LiveAssignmentCase { cases[it] },
            representation,
            register,
            Clock.fixed(now, ZoneOffset.UTC),
            policy,
        )
        val issuer = desk(AssignmentRepresentation { true })
        runBlocking {
            issuer.propose(id, scope.ceremony, maker)
            issuer.propose(otherId, other.ceremony, otherMaker)
        }
        val racing = desk(
            AssignmentRepresentation {
                barrier.await(10, TimeUnit.SECONDS)
                true
            },
        )
        val workers = Executors.newFixedThreadPool(2)
        try {
            val own = workers.submit {
                assertThrows(MakerCheckerViolation::class.java) {
                    runBlocking { racing.decide(id, AssignmentVote.ACCEPT, alias) }
                }
            }
            val independent = workers.submit<AssignmentDecision> {
                runBlocking { racing.decide(otherId, AssignmentVote.ACCEPT, alias) }
            }
            own.get(30, TimeUnit.SECONDS)
            assertEquals(otherId.toString(), independent.get(30, TimeUnit.SECONDS).review.id)
        } finally {
            workers.shutdownNow()
        }
        assertEquals(ProposalState.PROPOSED, register.pending(id)?.review?.state)
        assertNull(register.executed(scope.ceremony))
        assertNull(register.pending(otherId))
        val approved = checkNotNull(register.executed(other.ceremony)).review
        assertEquals(otherId.toString(), approved.id)
        assertEquals(otherMaker.personId, approved.proposerPersonId)
        assertEquals(alias.personId, approved.decidedByPersonId)
        assertTrue(sibling.sameAs(approved.action))
    }

    @Test
    fun `the database refuses stale evidence even when the application clock is behind`() {
        val past = now.minusSeconds(5)
        val old = AssignmentEvidence(scope, evidence.signers, evidence.delegationRevision, past)
        val proposal = AssignmentDecision.propose(id, old, maker, now.minusSeconds(6))
        assertThrows(SQLException::class.java) { register.insertIfCurrent(proposal) }
        assertNull(register.pending(id))
    }

    @Test
    fun `a pending case cannot be closed after its deadline by a delayed vote`() {
        val deadline = dataSource.connection.use { db ->
            db.createStatement().use { stmt ->
                stmt.executeQuery("SELECT clock_timestamp() + INTERVAL '3 seconds'").use { rows ->
                    check(rows.next())
                    rows.getTimestamp(1).toInstant()
                }
            }
        }
        val short = AssignmentEvidence(scope, evidence.signers, evidence.delegationRevision, deadline)
        val proposal = AssignmentDecision.propose(id, short, maker, now)
        assertTrue(register.insertIfCurrent(proposal))
        val decline = proposal.decide(AssignmentVote.DECLINE, checker, now, null)
        dataSource.connection.use { db ->
            val wait = "SELECT pg_sleep(GREATEST(0, EXTRACT(EPOCH FROM (? - clock_timestamp()))))"
            db.prepareStatement(wait).use { stmt ->
                stmt.setTimestamp(1, java.sql.Timestamp.from(deadline))
                stmt.execute()
            }
        }
        val error = assertThrows(SQLException::class.java) { register.finishOnce(proposal, decline) }
        assertEquals("23514", error.sqlState)
        assertEquals(ProposalState.PROPOSED, register.pending(id)?.review?.state)
    }

    @Test
    fun `evidence with submicrosecond precision is refused before it can consume a case id`() {
        val precise = AssignmentEvidence(
            scope,
            evidence.signers,
            evidence.delegationRevision,
            scope.expiresAt.minusNanos(1),
        )
        val proposal = AssignmentDecision.propose(id, precise, maker, now)
        assertFalse(register.insertIfCurrent(proposal))
        assertNull(register.pending(id))
    }

    @Test
    fun `each transition appends one audit event naming its actor`(): Unit = runBlocking {
        bank.propose(id, scope.ceremony, maker)
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        execute(REVOKE, id)
        assertEquals(
            listOf(
                "ASSIGNMENT_REVIEW_PROPOSED operator -",
                "ASSIGNMENT_REVIEW_EXECUTED risk ASSIGNMENT_CONFIRMED",
                "ASSIGNMENT_REVIEW_REVOKED withdrawer SIGNER_WITHDRAWN",
            ),
            events(),
        )
    }

    @Test
    fun `a transition whose audit event cannot be written is not retained`() {
        execute0(
            "CREATE FUNCTION test_refuse_event() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''no audit''; END;'",
        )
        try {
            execute0(
                "CREATE TRIGGER test_refuse_event BEFORE INSERT ON factoring_events " +
                    "FOR EACH ROW EXECUTE FUNCTION test_refuse_event()",
            )
            assertThrows(SQLException::class.java) { runBlocking { bank.propose(id, scope.ceremony, maker) } }
            assertNull(register.pending(id))
        } finally {
            execute0("DROP FUNCTION test_refuse_event() CASCADE")
        }
    }

    @Test
    fun `direct SQL cannot insert a review that skips the proposal rules`() {
        val signer = "'${evidence.signers.first()}'::uuid"
        listOf(
            mapOf(
                "status" to "'EXECUTED'",
                "checker_account" to "'risk'",
                "checker_id" to "gen_random_uuid()",
                "decided_at" to "clock_timestamp()",
                "reason_code" to "'ASSIGNMENT_CONFIRMED'",
            ),
            mapOf("proposed_at" to "clock_timestamp() + interval '1 minute'"),
            mapOf("legal_signers" to "ARRAY[$signer, $signer]"),
            mapOf("legal_signers" to "ARRAY[$signer, NULL]"),
            mapOf("maker_id" to signer),
            mapOf("maker_account" to "' '"),
            mapOf("request_id" to "'00000000-0000-0000-0000-000000000000'"),
            mapOf("agreement_binding" to "original_sha256"),
        ).forEach { change -> refused { insertCopy(change) } }
        assertNull(register.pending(id))
        assertEquals(emptyList<String>(), events())
        // Positive control: the unchanged row is accepted, so each refusal above came from its change.
        insertCopy(emptyMap())
        checkNotNull(register.pending(id))
    }

    @Test
    fun `direct SQL cannot bypass the decision, freeze, delete or truncate guards`(): Unit = runBlocking {
        bank.propose(id, scope.ceremony, maker)
        val vote = "UPDATE factoring_assignment_reviews SET status='EXECUTED', checker_account=%s, " +
            "checker_id=%s, decided_at=%s, reason_code=%s WHERE id=?"
        val good = listOf("'risk'", "gen_random_uuid()", "clock_timestamp()", "'ASSIGNMENT_CONFIRMED'")
        listOf(
            0 to "maker_account",
            1 to "maker_id",
            1 to "legal_signers[1]",
            2 to "clock_timestamp() + interval '1 minute'",
            3 to "'ASSIGNMENT_REFUSED'",
        ).forEach { (slot, bad) ->
            val values = good.toMutableList().also { it[slot] = bad }
            refused { execute(vote.format(*values.toTypedArray()), id) }
        }
        refused { execute(REVOKE, id) }
        refused { execute("UPDATE factoring_assignment_reviews SET document_id=gen_random_uuid() WHERE id=?", id) }
        refused { execute("DELETE FROM factoring_assignment_reviews WHERE id=?", id) }
        listOf(
            "factoring_assignment_reviews",
            "factoring_events",
            "factoring_party_links CASCADE",
        ).forEach { refused { execute0("TRUNCATE $it") } }
        assertEquals(ProposalState.PROPOSED, register.pending(id)?.review?.state)
        assertEquals(1, events().size)
        execute(vote.format(*good.toTypedArray()), id)
        assertEquals(2, events().size)
    }

    @Test
    fun `direct SQL cannot withdraw without an actor and reason, or rewrite a withdrawal`(): Unit = runBlocking {
        bank.propose(id, scope.ceremony, maker)
        bank.decide(id, AssignmentVote.ACCEPT, checker)
        val withdraw = "UPDATE factoring_assignment_reviews SET revoked_at=%s, revoked_by=%s, " +
            "revoker_id=%s, revocation_reason=%s WHERE id=?"
        val good = listOf("clock_timestamp()", "'withdrawer'", "gen_random_uuid()", "'SIGNER_WITHDRAWN'")
        listOf(
            0 to "clock_timestamp() + interval '1 minute'",
            1 to "NULL",
            1 to "' '",
            2 to "NULL",
            2 to "'00000000-0000-0000-0000-000000000000'",
            3 to "NULL",
            3 to "'free text'",
        ).forEach { (slot, bad) ->
            val values = good.toMutableList().also { it[slot] = bad }
            refused { execute(withdraw.format(*values.toTypedArray()), id) }
        }
        refused {
            val sql = withdraw.format(*good.toTypedArray()).replace(" WHERE", ", checker_account='x' WHERE")
            execute(sql, id)
        }
        checkNotNull(register.executed(scope.ceremony))
        execute(withdraw.format(*good.toTypedArray()), id)
        refused { execute(withdraw.format(*good.toTypedArray()), id) }
        assertNull(register.executed(scope.ceremony))
        assertEquals(3, events().size)
    }

    private fun refused(block: () -> Unit) {
        val error = assertThrows(SQLException::class.java) { block() }
        assertEquals("23514", error.sqlState, error.message)
    }

    /** Insert a valid proposal row written by hand, with the named columns replaced by SQL expressions. */
    private fun insertCopy(change: Map<String, String>) {
        val row = linkedMapOf(
            "id" to "'$id'::uuid",
            "business_id" to "'${scope.business}'::uuid",
            "facility_id" to "'${scope.facility}'",
            "request_id" to "'${scope.request}'::uuid",
            "offer_id" to "'${scope.offer}'::uuid",
            "ceremony_id" to "'${scope.ceremony}'::uuid",
            "document_id" to "'${scope.document}'::uuid",
            "authority_revision" to "'${scope.authorityRevision}'::uuid",
            "party_evidence" to "'${scope.partyEvidence}'::uuid",
            "evidence_version" to "${scope.evidenceVersion}",
            "original_sha256" to "'${scope.originalSha256}'",
            "agreement_binding" to "'${scope.agreementBinding}'",
            "offer_until" to "clock_timestamp() + interval '10 minutes'",
            "directory_revision" to "gen_random_uuid()",
            "legal_signers" to "ARRAY['${evidence.signers.first()}'::uuid]",
            "valid_until" to "clock_timestamp() + interval '5 minutes'",
            "maker_account" to "'operator'",
            "maker_id" to "gen_random_uuid()",
            "proposed_at" to "clock_timestamp() - interval '1 second'",
            "expires_at" to "clock_timestamp() + interval '4 minutes'",
            "status" to "'PROPOSED'",
        )
        change.forEach { (column, value) ->
            row[column] = if (value == "original_sha256") row.getValue(value) else value
        }
        execute0(
            "INSERT INTO factoring_assignment_reviews (${row.keys.joinToString()}) " +
                "VALUES (${row.values.joinToString()})",
        )
    }

    private fun events(): List<String> = dataSource.connection.use { db ->
        val sql = "SELECT event_type, actor, details::jsonb ->> 'reason' FROM factoring_events " +
            "WHERE aggregate_id = ? ORDER BY occurred_at"
        db.prepareStatement(sql).use { stmt ->
            stmt.setString(1, id.toString())
            stmt.executeQuery().use { rows ->
                generateSequence {
                    if (rows.next()) "${rows.getString(1)} ${rows.getString(2)} ${rows.getString(3) ?: "-"}" else null
                }.toList()
            }
        }
    }

    private fun execute0(sql: String) {
        dataSource.connection.use { db -> db.createStatement().use { it.execute(sql) } }
    }

    private fun advanceVersion() {
        execute(
            "UPDATE factoring_party_links SET evidence_version = evidence_version + 1 WHERE party_id = ?",
            scope.business,
        )
    }

    private fun execute(sql: String, vararg parameters: Any) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                parameters.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                assertEquals(1, statement.executeUpdate())
            }
        }
    }
}
