// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.application.thirdparty.ArrangementAction
import com.openbank.operationalresilience.domain.thirdparty.ArrangementScope
import com.openbank.operationalresilience.infrastructure.persistence.PgArrangementStore
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(PgAssessmentStoreIT.Profile::class)
@QuarkusTestResource(value = ResiliencePostgresResource::class, restrictToAnnotatedClass = true)
class PgArrangementStoreIT {
    @Inject lateinit var store: PgArrangementStore

    @Inject lateinit var dataSource: DataSource

    @Suppress("LongMethod") // One transaction scenario checks race, denial and rollback in order.
    @Test
    fun `transition locks grant and atomically writes state and audit`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val provider = UUID.randomUUID()
        val entity = "entity-$id"
        val scope = ArrangementScope(entity, "branch")
        dataSource.connection.use { c ->
            c.createStatement().use { sql ->
                sql.executeUpdate("INSERT INTO resilience_providers (id, created_at) VALUES ('$provider', now())")
                sql.executeUpdate(
                    "INSERT INTO resilience_arrangements (id, entity_id, establishment_id, created_at) VALUES ('$id', '$entity', 'branch', now())",
                )
                sql.executeUpdate(
                    """INSERT INTO resilience_arrangement_revisions
                    (arrangement_id, revision, entity_id, establishment_id, contracting_entity_id, provider_id,
                    service_description, service_kind, outsourcing, intra_group, owner_person_id, effective_from,
                    evidence_reference, state, created_at) VALUES
                    ('$id', 1, '$entity', 'branch', '$entity', '$provider', 'service', 'ICT', 'OUTSOURCING',
                    'EXTERNAL', 'owner', now(), 'evidence', 'DRAFT', now())
                    """.trimIndent(),
                )
                sql.executeUpdate(
                    """INSERT INTO resilience_entity_access_grants
                    (grant_id, person_id, entity_id, requested_by, approved_by, approved_at, valid_from, expires_at, approval_ref)
                    VALUES ('${UUID.randomUUID()}', 'maker', '$entity', 'requester', 'checker', now(),
                    now() - interval '1 minute', now() + interval '1 hour', 'test-approval')
                    """.trimIndent(),
                )
            }
        }
        val draft = requireNotNull(store.find(scope, id, 1))
        assertNull(store.find(scope.copy(entityId = "other"), id, 1))
        val maker = StaffIdentity("maker-account", "maker", false)
        val submission = draft.revision.submit(maker)
        assertEquals(
            1,
            List(2) {
                async { store.transition(scope, draft, submission, maker, ArrangementAction.SUBMIT) }
            }.awaitAll().count { it },
        )
        val submitted = requireNotNull(store.find(scope, id, 1))
        assertEquals(draft.rowVersion + 1, submitted.rowVersion)
        val checker = StaffIdentity("checker-account", "checker", true)
        val approval = submitted.revision.approve(checker)
        assertThrows(AccessDenied::class.java) {
            runBlocking { store.transition(scope, submitted, approval, checker, ArrangementAction.APPROVE) }
        }
        assertEquals(submitted, store.find(scope, id, 1))
        dataSource.connection.use { c ->
            c.createStatement().use { sql ->
                sql.executeUpdate(
                    """INSERT INTO resilience_entity_access_grants
                    (grant_id, person_id, entity_id, requested_by, approved_by, approved_at, valid_from, expires_at, approval_ref)
                    VALUES ('${UUID.randomUUID()}', 'checker', '$entity', 'requester', 'approver', now(),
                    now() - interval '1 minute', now() + interval '1 hour', 'test-approval')
                    """.trimIndent(),
                )
                sql.executeUpdate(
                    "ALTER TABLE operational_resilience_outbox ADD CONSTRAINT test_reject_arrangement_approval CHECK (event_type <> 'arrangement.approve') NOT VALID",
                )
            }
        }
        try {
            val failure = assertThrows(Exception::class.java) {
                runBlocking { store.transition(scope, submitted, approval, checker, ArrangementAction.APPROVE) }
            }
            assertEquals(
                true,
                generateSequence<Throwable>(failure) { it.cause }.any {
                    it.message?.contains("test_reject_arrangement_approval") == true
                },
            )
            assertEquals(submitted, store.find(scope, id, 1))
        } finally {
            dataSource.connection.use { c ->
                c.createStatement().use {
                    it.executeUpdate(
                        "ALTER TABLE operational_resilience_outbox DROP CONSTRAINT test_reject_arrangement_approval",
                    )
                }
            }
        }
        dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT event_type, payload::json->>'actorPersonId' FROM operational_resilience_outbox WHERE aggregate_id = ?",
            ).use { q ->
                q.setObject(1, id)
                q.executeQuery().use { rows ->
                    assertEquals(true, rows.next())
                    assertEquals("arrangement.submit", rows.getString(1))
                    assertEquals("maker", rows.getString(2))
                    assertEquals(false, rows.next())
                }
            }
        }
    }
}
