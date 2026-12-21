// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.domain.error.AccessDenied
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
