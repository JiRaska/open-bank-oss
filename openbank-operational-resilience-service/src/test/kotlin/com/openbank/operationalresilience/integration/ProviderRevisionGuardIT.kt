// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

@QuarkusTest
@TestProfile(PgAssessmentStoreIT.Profile::class)
@QuarkusTestResource(value = ResiliencePostgresResource::class, restrictToAnnotatedClass = true)
class ProviderRevisionGuardIT {
    @Inject lateinit var dataSource: DataSource

    @Test
    fun `provider revisions and their children stay immutable`() {
        val provider = seedCommittedRevision()
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { sql ->
                assertRejected(
                    connection,
                    sql,
                    "UPDATE resilience_provider_revisions SET legal_name = 'changed' " +
                        "WHERE provider_id = '$provider'",
                )
                assertRejected(
                    connection,
                    sql,
                    "DELETE FROM resilience_provider_revisions WHERE provider_id = '$provider'",
                )
                assertRejected(
                    connection,
                    sql,
                    "UPDATE resilience_provider_aliases SET alias = 'changed' WHERE provider_id = '$provider'",
                )
                assertRejected(
                    connection,
                    sql,
                    "UPDATE resilience_provider_identifiers SET value = '456' WHERE provider_id = '$provider'",
                )
            }
        }
    }

    @Test
    fun `provider revision children cannot be added after the revision commits`() {
        val provider = seedCommittedRevision()
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { sql ->
                assertRejected(
                    connection,
                    sql,
                    "INSERT INTO resilience_provider_aliases (provider_id, revision, alias) " +
                        "VALUES ('$provider', 1, 'later')",
                )
                assertRejected(
                    connection,
                    sql,
                    """
                    INSERT INTO resilience_provider_identifiers
                    (provider_id, revision, jurisdiction, scheme, value)
                    VALUES ('$provider', 1, 'CZ', 'ICO', '999')
                    """.trimIndent(),
                )
            }
        }
    }

    @Test
    fun `provider validity windows do not overlap`() {
        val provider = seedCommittedRevision()
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val mid = Instant.parse("2026-06-01T00:00:00Z")
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { sql ->
                assertRejected(
                    connection,
                    sql,
                    revisionInsert(provider, 2, start.plusSeconds(1), null),
                )
                sql.executeUpdate(revisionInsert(provider, 2, mid, null))
                connection.commit()
            }
        }
    }

    @Test
    fun `concurrent overlapping provider revisions cannot both commit`() {
        val provider = UUID.randomUUID()
        val start = Instant.parse("2026-01-01T00:00:00Z")
        dataSource.connection.use { setup ->
            setup.createStatement().use { sql ->
                sql.executeUpdate("INSERT INTO resilience_providers (id, created_at) VALUES ('$provider', now())")
            }
        }
        val started = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        dataSource.connection.use { first ->
            first.autoCommit = false
            first.createStatement().use { sql -> sql.executeUpdate(revisionInsert(provider, 1, start, null)) }
            val blocked = Thread {
                try {
                    dataSource.connection.use { second ->
                        second.autoCommit = false
                        started.countDown()
                        second.createStatement().use { sql ->
                            sql.executeUpdate(revisionInsert(provider, 2, start.plusSeconds(1), null))
                        }
                        second.commit()
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            blocked.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            Thread.sleep(300)
            first.commit()
            blocked.join(5_000)
        }
        assertTrue(generateSequence(failure.get()) { it.cause }.any { it is SQLException })
        dataSource.connection.use { check ->
            check.createStatement().use { sql ->
                sql.executeQuery(
                    "SELECT count(*) FROM resilience_provider_revisions WHERE provider_id = '$provider'",
                ).use { rows ->
                    rows.next()
                    assertEquals(1, rows.getInt(1))
                }
            }
        }
    }

    @Test
    fun `repeatable read overlapping provider revisions cannot both commit`() {
        val provider = UUID.randomUUID()
        val start = Instant.parse("2026-01-01T00:00:00Z")
        dataSource.connection.use { setup ->
            setup.createStatement().use { sql ->
                sql.executeUpdate("INSERT INTO resilience_providers (id, created_at) VALUES ('$provider', now())")
            }
        }
        val started = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        dataSource.connection.use { first ->
            first.transactionIsolation = java.sql.Connection.TRANSACTION_REPEATABLE_READ
            first.autoCommit = false
            first.createStatement().use { sql -> sql.executeUpdate(revisionInsert(provider, 1, start, null)) }
            val blocked = Thread {
                try {
                    dataSource.connection.use { second ->
                        second.transactionIsolation = java.sql.Connection.TRANSACTION_REPEATABLE_READ
                        second.autoCommit = false
                        started.countDown()
                        second.createStatement().use { sql ->
                            sql.executeUpdate(revisionInsert(provider, 2, start.plusSeconds(1), null))
                        }
                        second.commit()
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            blocked.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            Thread.sleep(300)
            first.commit()
            blocked.join(5_000)
        }
        assertTrue(generateSequence(failure.get()) { it.cause }.any { it is SQLException })
        dataSource.connection.use { check ->
            check.createStatement().use { sql ->
                sql.executeQuery(
                    "SELECT count(*) FROM resilience_provider_revisions WHERE provider_id = '$provider'",
                ).use { rows ->
                    rows.next()
                    assertEquals(1, rows.getInt(1))
                }
            }
        }
    }

    private fun seedCommittedRevision(): UUID {
        val provider = UUID.randomUUID()
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val mid = Instant.parse("2026-06-01T00:00:00Z")
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { sql ->
                sql.executeUpdate("INSERT INTO resilience_providers (id, created_at) VALUES ('$provider', now())")
                sql.executeUpdate(revisionInsert(provider, 1, start, mid))
                sql.executeUpdate(
                    "INSERT INTO resilience_provider_aliases (provider_id, revision, alias) " +
                        "VALUES ('$provider', 1, 'alias')",
                )
                sql.executeUpdate(
                    """
                    INSERT INTO resilience_provider_identifiers
                    (provider_id, revision, jurisdiction, scheme, value)
                    VALUES ('$provider', 1, 'CZ', 'ICO', '123')
                    """.trimIndent(),
                )
            }
            connection.commit()
        }
        return provider
    }

    private fun assertRejected(connection: java.sql.Connection, sql: java.sql.Statement, statement: String) {
        assertThrows(SQLException::class.java) { sql.executeUpdate(statement) }
        connection.rollback()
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
