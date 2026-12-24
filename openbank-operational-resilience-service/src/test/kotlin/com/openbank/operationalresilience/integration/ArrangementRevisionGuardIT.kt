// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(PgAssessmentStoreIT.Profile::class)
@QuarkusTestResource(value = ResiliencePostgresResource::class, restrictToAnnotatedClass = true)
class ArrangementRevisionGuardIT {
    @Inject lateinit var dataSource: DataSource

    @Test
    fun `database protects submitted history and permits only ordered transitions`() {
        dataSource.connection.use { connection ->
            val provider = UUID.randomUUID()
            val arrangement = UUID.randomUUID()
            connection.createStatement().use { sql ->
                sql.executeUpdate("INSERT INTO resilience_providers (id, created_at) VALUES ('$provider', now())")
                sql.executeUpdate(
                    "INSERT INTO resilience_arrangements (id, entity_id, establishment_id, created_at) VALUES ('$arrangement', 'bank', 'branch', now())",
                )
                val insert = """
                    INSERT INTO resilience_arrangement_revisions
                    (arrangement_id, revision, entity_id, establishment_id, contracting_entity_id, provider_id,
                     service_description, service_kind, outsourcing, intra_group, owner_person_id, effective_from,
                     evidence_reference, state, created_at)
                    VALUES ('$arrangement', 1, 'bank', 'branch', 'bank', '$provider', 'service',
                            'ICT', 'OUTSOURCING', 'EXTERNAL', 'owner', now(), 'evidence', 'DRAFT', now())
                """.trimIndent()
                assertThrows(SQLException::class.java) { sql.executeUpdate(insert.replace("'DRAFT'", "'ACTIVE'")) }
                sql.executeUpdate(insert)
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_arrangement_revisions SET state = 'TERMINATED' WHERE arrangement_id = '$arrangement'",
                    )
                }
                sql.executeUpdate(
                    "UPDATE resilience_arrangement_revisions SET state = 'SUBMITTED', submitted_by_person_id = 'maker', submitted_account = 'maker-account' WHERE arrangement_id = '$arrangement'",
                )
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_arrangement_revisions SET service_description = 'altered' WHERE arrangement_id = '$arrangement'",
                    )
                }
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "DELETE FROM resilience_arrangement_revisions WHERE arrangement_id = '$arrangement'",
                    )
                }
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_arrangement_revisions SET state = 'APPROVED', approved_by_person_id = 'checker', approved_account = 'checker-account', service_description = 'altered' WHERE arrangement_id = '$arrangement'",
                    )
                }
                sql.executeUpdate(
                    "UPDATE resilience_arrangement_revisions SET state = 'APPROVED', approved_by_person_id = 'checker', approved_account = 'checker-account' WHERE arrangement_id = '$arrangement'",
                )
                sql.executeUpdate(
                    "UPDATE resilience_arrangement_revisions SET state = 'ACTIVE' WHERE arrangement_id = '$arrangement'",
                )
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_arrangement_revisions SET state = 'DRAFT', submitted_by_person_id = NULL, submitted_account = NULL, approved_by_person_id = NULL, approved_account = NULL WHERE arrangement_id = '$arrangement'",
                    )
                }
                sql.executeUpdate(
                    "UPDATE resilience_arrangement_revisions SET state = 'TERMINATED' WHERE arrangement_id = '$arrangement'",
                )
            }
        }
    }
}
