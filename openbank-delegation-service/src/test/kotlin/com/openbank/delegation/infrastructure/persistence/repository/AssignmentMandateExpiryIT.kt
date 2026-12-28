// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure.persistence.repository

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The blocker must not modify the row: an updated tuple would force PostgreSQL to recheck the predicate. */
class AssignmentMandateExpiryIT {
    enum class Write { RESERVATION, RECEIPT }

    @Test
    fun `verified receipt in a live window advances exactly once`() {
        PostgreSQLContainer("postgres:18.6-alpine").use { pg ->
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
                prepareFixture(db, Write.RECEIPT)
                db.createStatement().use { assertEquals(1, it.executeUpdate(APPEND)) }
                assertEquals(1, db.scalar("SELECT count(*) FROM assignment_signature_receipts"))
                assertEquals(1, db.scalar("SELECT approved_count FROM assignment_mandates"))
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Write::class)
    fun `a mandate expiring while the writer waits cannot accept a reservation or receipt`(write: Write) {
        PostgreSQLContainer("postgres:18.6-alpine").use { pg ->
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { locker ->
                DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { writer ->
                    verifyRefusal(locker, writer, write)
                }
            }
        }
    }

    private fun verifyRefusal(locker: Connection, writer: Connection, write: Write) {
        prepareFixture(locker, write)
        val sql = if (write == Write.RESERVATION) RESERVE else APPEND
        val refusal = waitAcrossExpiry(locker, writer, sql)
        assertEquals("23514", refusal?.sqlState, "Expired $write must fail the evidence check")
        val priorSteps = if (write == Write.RESERVATION) 0 else 1
        assertEquals(priorSteps, locker.scalar("SELECT count(*) FROM assignment_signature_steps"))
        assertEquals(0, locker.scalar("SELECT count(*) FROM assignment_signature_receipts"))
        assertEquals(0, locker.scalar("SELECT approved_count FROM assignment_mandates"))
    }

    private fun prepareFixture(db: Connection, write: Write) {
        db.installAssignmentSchema()
        db.createStatement().use { stmt ->
            assertEquals(1, stmt.executeUpdate(MANDATE))
            if (write == Write.RECEIPT) assertEquals(1, stmt.executeUpdate(RESERVE))
        }
    }

    private fun waitAcrossExpiry(locker: Connection, writer: Connection, sql: String): SQLException? {
        val writerId = writer.scalar("SELECT pg_backend_pid()")
        locker.autoCommit = false
        // NO KEY UPDATE allows FK key-share checks to proceed. Only the mandate writer must wait.
        locker.scalar("SELECT 1 FROM assignment_mandates FOR NO KEY UPDATE")
        val attempt = CompletableFuture.supplyAsync {
            try {
                writer.createStatement().use { it.executeUpdate(sql) }
                null
            } catch (failure: SQLException) {
                failure
            }
        }
        try {
            val blocked = "SELECT CAST(pg_backend_pid() = ANY(pg_blocking_pids($writerId)) AS int)"
            val active = "SELECT CAST(clock_timestamp() < valid_until AS int) FROM assignment_mandates"
            while (locker.scalar(blocked) == 0) {
                check(!attempt.isDone && locker.scalar(active) == 1) {
                    "Expected the writer to queue on the mandate before expiry"
                }
            }
            assertEquals(1, locker.scalar(active))
            locker.createStatement().use {
                it.execute(
                    "SELECT pg_sleep(extract(epoch FROM valid_until - clock_timestamp())) FROM assignment_mandates",
                )
            }
            assertEquals(
                1,
                locker.scalar("SELECT CAST(clock_timestamp() >= valid_until AS int) FROM assignment_mandates"),
            )
        } finally {
            locker.rollback()
        }
        return attempt.get(10, TimeUnit.SECONDS)
    }

    private fun Connection.scalar(sql: String): Int = createStatement().use { stmt ->
        stmt.executeQuery(sql).use { row ->
            check(row.next())
            row.getInt(1)
        }
    }

    private companion object {
        const val MANDATE = """
            INSERT INTO assignment_mandates (
                ceremony_id, business_id, revision, agreement_binding, document_id, original_sha256,
                rule_snapshot, signers, valid_from, valid_until
            ) SELECT gen_random_uuid(), party, gen_random_uuid(), repeat('f',64), gen_random_uuid(), repeat('e',64),
                     jsonb_build_object('principalPartyId', party), ARRAY[gen_random_uuid(), gen_random_uuid()],
                     clock_timestamp(), clock_timestamp() + interval '4 seconds'
              FROM (SELECT gen_random_uuid() AS party) fixture
        """
        const val RESERVE = """
            INSERT INTO assignment_signature_steps (
                ceremony_id, business_id, revision, agreement_binding, position_no, signer_id, challenge_id, operation_binding
            ) SELECT ceremony_id, business_id, revision, agreement_binding, 1, signers[1], gen_random_uuid(), repeat('a',64)
                FROM assignment_mandates
        """
        const val APPEND = """
            INSERT INTO assignment_signature_receipts (
                ceremony_id, business_id, revision, operation_binding, position_no, signer_id, challenge_id,
                document_receipt_id, signed_at, document_id, original_sha256, signed_artifact_sha256
            ) SELECT ceremony_id, business_id, revision, operation_binding, position_no, signer_id, challenge_id,
                     gen_random_uuid(), clock_timestamp(), document_id, original_sha256, repeat('b',64)
                FROM assignment_signature_steps JOIN assignment_mandates USING (ceremony_id, business_id, revision)
        """
    }
}
