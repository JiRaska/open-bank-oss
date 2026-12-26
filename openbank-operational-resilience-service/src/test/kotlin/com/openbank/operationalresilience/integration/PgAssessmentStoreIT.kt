// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.operationalresilience.application.bia.AssessmentAction
import com.openbank.operationalresilience.application.bia.AssessmentPrincipal
import com.openbank.operationalresilience.application.bia.AssessmentScope
import com.openbank.operationalresilience.infrastructure.persistence.PgAssessmentStore
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(PgAssessmentStoreIT.Profile::class)
@QuarkusTestResource(value = ResiliencePostgresResource::class, restrictToAnnotatedClass = true)
class PgAssessmentStoreIT {
    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.oidc.enabled" to "false",
            "quarkus.scheduler.enabled" to "false",
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.devservices.enabled" to "false",
            "mp.messaging.outgoing.resilience-events-out.connector" to "smallrye-in-memory",
        )
    }

    @Inject lateinit var store: PgAssessmentStore

    @Inject lateinit var dataSource: DataSource

    @Test
    fun `competing submissions write one state change and one event with scoped reads`(): Unit = runBlocking {
        val functionId = UUID.randomUUID()
        val assessmentId = UUID.randomUUID()
        val entity = "entity-${UUID.randomUUID()}"
        val scope = AssessmentScope(entity, "branch")
        seedDraft(functionId, assessmentId, entity)
        val record = requireNotNull(store.find(scope, assessmentId.toString(), 1))
        val maker = AssessmentPrincipal("maker-account", "maker", true)
        val next = record.assessment.submit(maker)
        val results = List(2) {
            async { store.transition(scope, record, next, maker, AssessmentAction.SUBMIT) }
        }.awaitAll()
        assertEquals(1, results.count { it })
        assertNull(store.find(scope.copy(entityId = "other"), assessmentId.toString(), 1))
        val submitted = requireNotNull(store.find(scope, assessmentId.toString(), 1))
        assertEquals(record.rowVersion + 1, submitted.rowVersion)
        val checker = AssessmentPrincipal("checker-account", "checker", true)
        val approval = submitted.assessment.approve(checker, java.time.Instant.now())
        assertThrows(AccessDenied::class.java) {
            runBlocking { store.transition(scope, submitted, approval, checker, AssessmentAction.APPROVE) }
        }
        assertEquals(submitted.rowVersion, requireNotNull(store.find(scope, assessmentId.toString(), 1)).rowVersion)
        assertSubmittedImmutable(assessmentId)
        approveAndAssertEvidence(scope, assessmentId, entity, submitted, approval, checker)
    }

    @Test
    @Suppress("LongMethod") // Exercise rollback and racing approvals against the same persisted history.
    fun `approval supersedes atomically and stale approvals cannot undo it`(): Unit = runBlocking {
        val function = UUID.randomUUID()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val entity = "entity-${UUID.randomUUID()}"
        val scope = AssessmentScope(entity, "branch")
        val maker = AssessmentPrincipal("maker-account", "maker", true)
        val checker = AssessmentPrincipal("checker-account", "checker", true)
        seedDraft(function, first, entity)
        val draft = requireNotNull(store.find(scope, first.toString(), 1))
        assertTrue(store.transition(scope, draft, draft.assessment.submit(maker), maker, AssessmentAction.SUBMIT))
        val submitted = requireNotNull(store.find(scope, first.toString(), 1))
        approveAndAssertEvidence(
            scope,
            first,
            entity,
            submitted,
            submitted.assessment.approve(checker, java.time.Instant.now()),
            checker,
        )
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                INSERT INTO resilience_bia_revisions
                  (assessment_id, revision, function_id, entity_id, establishment_id, owner_id, state,
                   max_disruption_seconds, recovery_time_seconds, minimum_service, assumptions, graph_version, created_at)
                VALUES (?, 1, ?, ?, 'branch', 'owner', 'DRAFT', 28800, 14400, 'payments', 'staff', 'graph-1', now())
                """.trimIndent(),
            ).use {
                it.setObject(1, second)
                it.setObject(2, function)
                it.setString(3, entity)
                it.executeUpdate()
            }
            c.prepareStatement(
                """
                INSERT INTO resilience_bia_impact_bands
                  (assessment_id, revision, after_seconds, financial, customer, regulatory, operational, reputational)
                VALUES (?, 1, 3600, 'unknown', 'delay', 'unknown', 'delay', 'unknown')
                """.trimIndent(),
            ).use {
                it.setObject(1, second)
                it.executeUpdate()
            }
        }
        val nextDraft = requireNotNull(store.find(scope, second.toString(), 1))
        assertTrue(
            store.transition(scope, nextDraft, nextDraft.assessment.submit(maker), maker, AssessmentAction.SUBMIT),
        )
        val nextSubmitted = requireNotNull(store.find(scope, second.toString(), 1))
        val nextApproval = nextSubmitted.assessment.approve(checker, java.time.Instant.now())
        // Force the replacement's approval event to fail after the previous row was superseded.
        dataSource.connection.use { c ->
            c.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE FUNCTION test_reject_bia_approval() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN
                        IF NEW.event_type = 'bia.approve' AND NEW.aggregate_id = '$second'::uuid THEN
                            RAISE EXCEPTION 'injected outbox failure';
                        END IF;
                        RETURN NEW;
                    END;
                    ${'$'}${'$'}
                    """.trimIndent(),
                )
                statement.execute(
                    "CREATE TRIGGER test_reject_bia_approval BEFORE INSERT ON operational_resilience_outbox FOR EACH ROW EXECUTE FUNCTION test_reject_bia_approval()",
                )
            }
        }
        try {
            assertThrows(Exception::class.java) {
                runBlocking { store.transition(scope, nextSubmitted, nextApproval, checker, AssessmentAction.APPROVE) }
            }
        } finally {
            dataSource.connection.use { c ->
                c.createStatement().use { statement ->
                    statement.execute("DROP TRIGGER test_reject_bia_approval ON operational_resilience_outbox")
                    statement.execute("DROP FUNCTION test_reject_bia_approval()")
                }
            }
        }
        assertEquals("APPROVED", requireNotNull(store.find(scope, first.toString(), 1)).assessment.state.name)
        assertEquals("SUBMITTED", requireNotNull(store.find(scope, second.toString(), 1)).assessment.state.name)
        dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT count(*) FROM operational_resilience_outbox WHERE aggregate_id=? AND event_type='bia.supersede'",
            ).use {
                it.setObject(1, first)
                it.executeQuery().use { rows ->
                    rows.next()
                    assertEquals(0, rows.getInt(1))
                }
            }
        }
        val stale = nextSubmitted.copy(rowVersion = nextSubmitted.rowVersion - 1)
        assertTrue(!store.transition(scope, stale, nextApproval, checker, AssessmentAction.APPROVE))
        assertEquals("APPROVED", requireNotNull(store.find(scope, first.toString(), 1)).assessment.state.name)
        val attempts = List(2) {
            async { store.transition(scope, nextSubmitted, nextApproval, checker, AssessmentAction.APPROVE) }
        }.awaitAll()
        assertEquals(1, attempts.count { it })
        assertEquals("SUPERSEDED", requireNotNull(store.find(scope, first.toString(), 1)).assessment.state.name)
        assertEquals("APPROVED", requireNotNull(store.find(scope, second.toString(), 1)).assessment.state.name)
        dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT payload::json->>'eventType', payload::json->>'actorPersonId', payload::json->>'schemaVersion' FROM operational_resilience_outbox WHERE aggregate_id=? AND event_type='bia.supersede'",
            ).use {
                it.setObject(1, first)
                it.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("bia.supersede", rows.getString(1))
                    assertEquals("checker", rows.getString(2))
                    assertEquals("1", rows.getString(3))
                    assertTrue(!rows.next())
                }
            }
        }
    }

    @Test
    fun `failed replacement keeps the previous approved BIA`(): Unit = runBlocking {
        val function = UUID.randomUUID()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val entity = "entity-${UUID.randomUUID()}"
        val scope = AssessmentScope(entity, "branch")
        val maker = AssessmentPrincipal("maker-account", "maker", true)
        val checker = AssessmentPrincipal("checker-account", "checker", true)
        seedApproved(function, first, entity, scope, maker, checker)
        seedSubmittedReplacement(function, second, entity, maker, scope)
        val nextSubmitted = requireNotNull(store.find(scope, second.toString(), 1))
        val nextApproval = nextSubmitted.assessment.approve(checker, java.time.Instant.now())
        skipReplacementApproval(second)
        try {
            assertThrows(Exception::class.java) {
                runBlocking { store.transition(scope, nextSubmitted, nextApproval, checker, AssessmentAction.APPROVE) }
            }
        } finally {
            restoreReplacementApproval()
        }
        assertEquals("APPROVED", requireNotNull(store.find(scope, first.toString(), 1)).assessment.state.name)
        assertEquals("SUBMITTED", requireNotNull(store.find(scope, second.toString(), 1)).assessment.state.name)
        assertEquals(0, supersedeEvents(first))
    }

    @Test
    fun `a stale submitted BIA cannot supersede a newer approved one`(): Unit = runBlocking {
        val function = UUID.randomUUID()
        val older = UUID.randomUUID()
        val newer = UUID.randomUUID()
        val entity = "entity-${UUID.randomUUID()}"
        val scope = AssessmentScope(entity, "branch")
        val maker = AssessmentPrincipal("maker-account", "maker", true)
        val checker = AssessmentPrincipal("checker-account", "checker", true)
        seedDraft(function, older, entity)
        val olderDraft = requireNotNull(store.find(scope, older.toString(), 1))
        assertTrue(
            store.transition(scope, olderDraft, olderDraft.assessment.submit(maker), maker, AssessmentAction.SUBMIT),
        )
        seedSubmittedReplacement(function, newer, entity, maker, scope)
        val newerSubmitted = requireNotNull(store.find(scope, newer.toString(), 1))
        approveAndAssertEvidence(
            scope,
            newer,
            entity,
            newerSubmitted,
            newerSubmitted.assessment.approve(checker, java.time.Instant.now()),
            checker,
        )
        val stale = requireNotNull(store.find(scope, older.toString(), 1))
        val staleApproval = stale.assessment.approve(checker, java.time.Instant.now())
        assertThrows(Conflict::class.java) {
            runBlocking { store.transition(scope, stale, staleApproval, checker, AssessmentAction.APPROVE) }
        }
        assertEquals("APPROVED", requireNotNull(store.find(scope, newer.toString(), 1)).assessment.state.name)
        assertEquals("SUBMITTED", requireNotNull(store.find(scope, older.toString(), 1)).assessment.state.name)
        assertEquals(0, supersedeEvents(newer))
    }

    private suspend fun seedApproved(
        functionId: UUID,
        assessmentId: UUID,
        entity: String,
        scope: AssessmentScope,
        maker: AssessmentPrincipal,
        checker: AssessmentPrincipal,
    ) {
        seedDraft(functionId, assessmentId, entity)
        val draft = requireNotNull(store.find(scope, assessmentId.toString(), 1))
        assertTrue(store.transition(scope, draft, draft.assessment.submit(maker), maker, AssessmentAction.SUBMIT))
        val submitted = requireNotNull(store.find(scope, assessmentId.toString(), 1))
        approveAndAssertEvidence(
            scope,
            assessmentId,
            entity,
            submitted,
            submitted.assessment.approve(checker, java.time.Instant.now()),
            checker,
        )
    }

    private fun skipReplacementApproval(assessmentId: UUID) {
        dataSource.connection.use { c ->
            c.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE FUNCTION test_skip_bia_replacement() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN
                        IF NEW.assessment_id = '$assessmentId'::uuid AND NEW.state = 'APPROVED' THEN
                            RETURN NULL;
                        END IF;
                        RETURN NEW;
                    END;
                    ${'$'}${'$'}
                    """.trimIndent(),
                )
                statement.execute(
                    "CREATE TRIGGER test_skip_bia_replacement BEFORE UPDATE ON resilience_bia_revisions FOR EACH ROW EXECUTE FUNCTION test_skip_bia_replacement()",
                )
            }
        }
    }

    private fun restoreReplacementApproval() {
        dataSource.connection.use { c ->
            c.createStatement().use { statement ->
                statement.execute("DROP TRIGGER test_skip_bia_replacement ON resilience_bia_revisions")
                statement.execute("DROP FUNCTION test_skip_bia_replacement()")
            }
        }
    }

    private fun supersedeEvents(assessmentId: UUID): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM operational_resilience_outbox WHERE aggregate_id=? AND event_type='bia.supersede'",
        ).use { statement ->
            statement.setObject(1, assessmentId)
            statement.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private suspend fun seedSubmittedReplacement(
        functionId: UUID,
        assessmentId: UUID,
        entity: String,
        maker: AssessmentPrincipal,
        scope: AssessmentScope,
    ) {
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                INSERT INTO resilience_bia_revisions
                  (assessment_id, revision, function_id, entity_id, establishment_id, owner_id, state,
                   max_disruption_seconds, recovery_time_seconds, minimum_service, assumptions, graph_version, created_at)
                VALUES (?, 1, ?, ?, 'branch', 'owner', 'DRAFT', 28800, 14400, 'payments', 'staff', 'graph-1', now())
                """.trimIndent(),
            ).use {
                it.setObject(1, assessmentId)
                it.setObject(2, functionId)
                it.setString(3, entity)
                it.executeUpdate()
            }
            c.prepareStatement(
                """
                INSERT INTO resilience_bia_impact_bands
                  (assessment_id, revision, after_seconds, financial, customer, regulatory, operational, reputational)
                VALUES (?, 1, 3600, 'unknown', 'delay', 'unknown', 'delay', 'unknown')
                """.trimIndent(),
            ).use {
                it.setObject(1, assessmentId)
                it.executeUpdate()
            }
        }
        val draft = requireNotNull(store.find(scope, assessmentId.toString(), 1))
        assertTrue(store.transition(scope, draft, draft.assessment.submit(maker), maker, AssessmentAction.SUBMIT))
    }

    private fun seedDraft(functionId: UUID, assessmentId: UUID, entity: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO resilience_entity_access_grants
                    (grant_id, person_id, entity_id, requested_by, approved_by, approved_at, valid_from, expires_at, approval_ref)
                VALUES (?, 'maker', ?, 'requester', 'checker', now(), now() - interval '1 minute',
                        now() + interval '1 hour', 'test-approval')
                """.trimIndent(),
            ).use {
                it.setObject(1, UUID.randomUUID())
                it.setString(2, entity)
                it.executeUpdate()
            }
            connection.prepareStatement(
                "INSERT INTO resilience_business_functions " +
                    "(id, entity_id, establishment_id, name, owner_id, created_at) " +
                    "VALUES (?, ?, 'branch', 'payments', 'owner', now())",
            ).use {
                it.setObject(1, functionId)
                it.setString(2, entity)
                it.executeUpdate()
            }
            connection.prepareStatement(
                """
                INSERT INTO resilience_bia_revisions
                  (assessment_id, revision, function_id, entity_id, establishment_id, owner_id, state,
                   max_disruption_seconds, recovery_time_seconds, minimum_service, assumptions, graph_version, created_at)
                VALUES (?, 1, ?, ?, 'branch', 'owner', 'DRAFT', 28800, 14400, 'payments', 'staff', 'graph-1', now())
                """.trimIndent(),
            ).use {
                it.setObject(1, assessmentId)
                it.setObject(2, functionId)
                it.setString(3, entity)
                it.executeUpdate()
            }
            connection.prepareStatement(
                """
                INSERT INTO resilience_bia_impact_bands
                  (assessment_id, revision, after_seconds, financial, customer, regulatory, operational, reputational)
                VALUES (?, 1, 3600, 'unknown', 'delay', 'unknown', 'delay', 'unknown')
                """.trimIndent(),
            ).use {
                it.setObject(1, assessmentId)
                it.executeUpdate()
            }
        }
    }

    private fun assertSubmittedImmutable(assessmentId: UUID) {
        dataSource.connection.use { connection ->
            assertThrows(SQLException::class.java) {
                connection.prepareStatement(
                    "UPDATE resilience_bia_impact_bands SET financial='rewrite' WHERE assessment_id=?",
                ).use {
                    it.setObject(1, assessmentId)
                    it.executeUpdate()
                }
            }
            assertThrows(SQLException::class.java) {
                connection.prepareStatement(
                    "UPDATE resilience_bia_revisions SET assumptions='rewrite',row_version=row_version+1 WHERE assessment_id=?",
                ).use {
                    it.setObject(1, assessmentId)
                    it.executeUpdate()
                }
            }
        }
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*) FROM operational_resilience_outbox WHERE aggregate_id = ?",
            ).use {
                it.setObject(1, assessmentId)
                it.executeQuery().use { rows ->
                    rows.next()
                    assertEquals(1, rows.getInt(1))
                }
            }
        }
    }

    private suspend fun approveAndAssertEvidence(
        scope: AssessmentScope,
        assessmentId: UUID,
        entity: String,
        submitted: com.openbank.operationalresilience.application.bia.StoredAssessment,
        approval: com.openbank.operationalresilience.domain.bia.BusinessImpactAssessment,
        checker: AssessmentPrincipal,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO resilience_entity_access_grants
                    (grant_id, person_id, entity_id, requested_by, approved_by, approved_at, valid_from, expires_at, approval_ref)
                VALUES (?, 'checker', ?, 'requester', 'independent-approver', now(), now() - interval '1 minute',
                        now() + interval '1 hour', 'test-approval')
                """.trimIndent(),
            ).use {
                it.setObject(1, UUID.randomUUID())
                it.setString(2, entity)
                it.executeUpdate()
            }
        }
        assertTrue(store.transition(scope, submitted, approval, checker, AssessmentAction.APPROVE))
        val approved = requireNotNull(store.find(scope, assessmentId.toString(), 1)).assessment
        assertEquals("maker", approved.submittedBy)
        assertEquals("maker-account", approved.submittedAccount)
        assertEquals("checker", approved.approvedBy)
        assertEquals("checker-account", approved.approvedAccount)
        dataSource.connection.use { connection ->
            assertThrows(SQLException::class.java) {
                connection.prepareStatement(
                    "DELETE FROM resilience_bia_impact_bands WHERE assessment_id=?",
                ).use {
                    it.setObject(1, assessmentId)
                    it.executeUpdate()
                }
            }
            connection.prepareStatement(
                "SELECT payload::json->>'occurredAt' AS occurred,payload::json->>'actorPersonId' AS person," +
                    "payload::json->>'schemaVersion' AS version,payload::json->>'eventType' AS type " +
                    "FROM operational_resilience_outbox WHERE aggregate_id=? AND event_type='bia.approve'",
            ).use {
                it.setObject(1, assessmentId)
                it.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("checker", rows.getString("person"))
                    assertEquals("1", rows.getString("version"))
                    assertEquals("bia.approve", rows.getString("type"))
                    assertTrue(java.time.Instant.parse(rows.getString("occurred")).isAfter(java.time.Instant.EPOCH))
                }
            }
        }
    }
}
