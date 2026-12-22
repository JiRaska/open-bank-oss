// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class FactoringPostingIntentSchemaIT {
    @Inject
    lateinit var db: DataSource

    @Test
    fun `stores a reserved date and binds both accounting identities uniquely`() {
        val key = newKey()
        val transactionId = UUID.randomUUID()
        insert(key, transactionId)
        db.connection.use { connection ->
            connection.prepareStatement(
                "SELECT transaction_id, fingerprint, posting_date, created_at " +
                    "FROM ledger_factoring_posting_intents WHERE idempotency_key = ?",
            ).use { query ->
                query.setString(1, key)
                query.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals(transactionId, rows.getObject("transaction_id", UUID::class.java))
                    assertEquals(FINGERPRINT, rows.getString("fingerprint"))
                    assertEquals(POSTING_DATE, rows.getObject("posting_date", LocalDate::class.java))
                    assertNotNull(rows.getTimestamp("created_at"))
                }
            }
        }
        assertEquals("23505", assertThrows(SQLException::class.java) { insert(key, UUID.randomUUID()) }.sqlState)
        assertEquals("23505", assertThrows(SQLException::class.java) { insert(newKey(), transactionId) }.sqlState)
    }

    @Test
    fun `same intent key cannot reserve two different transactions concurrently`() {
        val key = newKey()
        val gate = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val outcomes = List(2) {
                executor.submit<String> {
                    gate.await(10, TimeUnit.SECONDS)
                    try {
                        insert(key, UUID.randomUUID())
                        "committed"
                    } catch (error: SQLException) {
                        error.sqlState
                    }
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(listOf("23505", "committed"), outcomes.sorted())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `rejects malformed factoring identities and fingerprints`() {
        assertEquals(
            "23514",
            assertThrows(SQLException::class.java) {
                insert("other:${UUID.randomUUID()}", UUID.randomUUID())
            }.sqlState,
        )
        assertEquals(
            "23514",
            assertThrows(SQLException::class.java) {
                insert("factoring:", UUID.randomUUID())
            }.sqlState,
        )
        assertEquals(
            "23514",
            assertThrows(SQLException::class.java) {
                insert(newKey(), UUID.randomUUID(), fingerprint = "x".repeat(64))
            }.sqlState,
        )
    }

    private fun insert(key: String, transactionId: UUID, fingerprint: String = FINGERPRINT) {
        db.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO ledger_factoring_posting_intents " +
                    "(idempotency_key, transaction_id, fingerprint, posting_date) VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, key)
                statement.setObject(2, transactionId)
                statement.setString(3, fingerprint)
                statement.setObject(4, POSTING_DATE)
                statement.executeUpdate()
            }
        }
    }

    private fun newKey() = "factoring:funding:${UUID.randomUUID()}"

    private companion object {
        val FINGERPRINT = "a".repeat(64)
        val POSTING_DATE: LocalDate = LocalDate.of(2026, 12, 20)
    }
}
