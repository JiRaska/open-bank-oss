// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(PgAssessmentStoreIT.Profile::class)
@QuarkusTestResource(value = ResiliencePostgresResource::class, restrictToAnnotatedClass = true)
class ProviderRevisionGuardIT {
    @Inject lateinit var dataSource: DataSource

    @Test
    fun `provider revisions stay immutable and validity windows do not overlap`() {
        dataSource.connection.use { connection ->
            val provider = UUID.randomUUID()
            val start = Instant.parse("2026-01-01T00:00:00Z")
            val mid = Instant.parse("2026-06-01T00:00:00Z")
            connection.createStatement().use { sql ->
                sql.executeUpdate("INSERT INTO resilience_providers (id, created_at) VALUES ('$provider', now())")
                sql.executeUpdate(revisionInsert(provider, 1, start, mid))
                sql.executeUpdate(
                    "INSERT INTO resilience_provider_aliases (provider_id, revision, alias) VALUES ('$provider', 1, 'alias')",
                )
                sql.executeUpdate(
                    """
                    INSERT INTO resilience_provider_identifiers
                    (provider_id, revision, jurisdiction, scheme, value)
                    VALUES ('$provider', 1, 'CZ', 'ICO', '123')
                    """.trimIndent(),
                )
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_provider_revisions SET legal_name = 'changed' WHERE provider_id = '$provider'",
                    )
                }
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate("DELETE FROM resilience_provider_revisions WHERE provider_id = '$provider'")
                }
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_provider_aliases SET alias = 'changed' WHERE provider_id = '$provider'",
                    )
                }
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(
                        "UPDATE resilience_provider_identifiers SET value = '456' WHERE provider_id = '$provider'",
                    )
                }
                assertThrows(SQLException::class.java) {
                    sql.executeUpdate(revisionInsert(provider, 2, start.plusSeconds(1), null))
                }
                sql.executeUpdate(revisionInsert(provider, 2, mid, null))
            }
        }
    }

    private fun revisionInsert(provider: UUID, revision: Int, from: Instant, until: Instant?): String {
        val untilSql = until?.let { "'$it'" } ?: "NULL"
        return """
            INSERT INTO resilience_provider_revisions
            (provider_id, revision, legal_name, effective_from, effective_until, evidence_reference, created_at)
            VALUES ('$provider', $revision, 'Provider', '$from', $untilSql, 'evidence', now())
        """.trimIndent()
    }
}
