// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.MigratedPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AdminElevationStoreTest {
    private val request =
        ElevationRequest(
            "Repair a stuck legal case for issue triage",
            "OB-12",
            listOf("ROLE_LEGAL_APPROVER"),
            ElevationAccess.READ,
        )

    @Test
    fun `approval needs a different admin and only then starts the TTL`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        val pending = store.request("maker", request, requireApproval = true, ttl = Duration.ofMinutes(60))
        assertEquals(ElevationStatus.PENDING_APPROVAL, pending.status)
        assertNull(store.live("maker"), "pending grants nothing")
        assertThrows(ElevationConflictException::class.java) {
            store.approve(pending.id, "maker", Duration.ofMinutes(60))
        }
        val active = store.approve(pending.id, "checker", Duration.ofMinutes(60))
        assertEquals("checker", active.approvedBy)
        assertNotNull(store.live("maker"))
        store.end("maker")
    }

    @Test
    fun `ending a pending elevation closes it without a grant`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        val subject = "pending-${UUID.randomUUID()}"
        val pending = store.request(subject, request, requireApproval = true, ttl = Duration.ofMinutes(60))

        val ended = store.end(subject)

        assertEquals(ElevationStatus.ENDED, ended?.status)
        assertNull(store.live(subject))
        assertThrows(ElevationConflictException::class.java) {
            store.approve(pending.id, "checker", Duration.ofMinutes(60))
        }
        assertEquals(1L, eventCount(pending.id, "ENDED"))
        assertNull(store.verifyChain())
    }

    @Test
    fun `final request admission is linearized with revocation and expiry`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        val subject = "admission-${UUID.randomUUID()}"
        val granted = store.request(subject, request, requireApproval = false, ttl = Duration.ofMinutes(5))
        val stale = store.live(subject)!!

        assertTrue(store.recordUse(stale, subject, "GET", "/api/v1/legal-cases"))
        assertEquals(1L, requestCount(granted.id))

        store.end(subject)
        assertFalse(store.recordUse(stale, subject, "GET", "/api/v1/legal-cases"))
        assertEquals(1L, requestCount(granted.id), "a revoked snapshot cannot pass final admission")

        val expiringSubject = "expiry-${UUID.randomUUID()}"
        val expiring = store.request(expiringSubject, request, requireApproval = false, ttl = Duration.ofMinutes(5))
        val expiringSnapshot = store.live(expiringSubject)!!
        val originalClock = store.clock
        try {
            store.clock = java.time.Clock.offset(originalClock, Duration.ofMinutes(6))
            assertFalse(store.recordUse(expiringSnapshot, expiringSubject, "GET", "/api/v1/legal-cases"))
            assertEquals(1L, eventCount(expiring.id, "REQUEST"), "the denied expiry attempt remains audited")
        } finally {
            store.clock = originalClock
        }
        assertNull(store.verifyChain())
    }

    @Test
    fun `the database rejects an active elevation without an expiry`() {
        val subject = "null-expiry-${UUID.randomUUID()}"
        val error = assertThrows(SQLException::class.java) {
            db.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO legal_admin_elevation
                      (elevation_id, subject, roles, access, reason, ticket_ref, status, requested_at, granted_at,
                       expires_at)
                    VALUES (?, ?, ?, 'READ', 'Repair a stuck legal case for issue triage', '#18805', 'ACTIVE',
                            now(), now(), NULL)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setString(2, subject)
                    statement.setArray(3, connection.createArrayOf("text", arrayOf("ROLE_LEGAL_OFFICER")))
                    statement.executeUpdate()
                }
            }
        }
        assertEquals("23514", error.sqlState)
        assertEquals(0L, scalar("SELECT count(*) FROM legal_admin_elevation WHERE subject = '$subject'"))
    }

    @Test
    fun `the log is append-only and a tampered row breaks the chain`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        store.request("tamper", request, requireApproval = false, ttl = Duration.ofMinutes(5))
        assertThrows(Exception::class.java) {
            db.dataSource.connection.use {
                it.createStatement().execute("UPDATE legal_admin_elevation_log SET reason = 'x'")
            }
        }
        assertThrows(Exception::class.java) {
            db.dataSource.connection.use { it.createStatement().execute("DELETE FROM legal_admin_elevation_log") }
        }
        // A superuser who disables the trigger and rewrites a row is still caught by the chain.
        withFirstAuditRowTampered { assertNotNull(store.verifyChain()) }
        assertNull(store.verifyChain())
    }

    @Test
    fun `deleting the newest audit row breaks the chain`() {
        MigratedPostgres().use { isolatedDb ->
            val store = PostgresAdminElevationStore(isolatedDb.dataSource)
            store.request("tail-delete", request, requireApproval = false, ttl = Duration.ofMinutes(5))

            setAuditTriggerEnabled(false, isolatedDb)
            try {
                deleteNewestAuditRow(isolatedDb)
                assertNotNull(store.verifyChain())
            } finally {
                setAuditTriggerEnabled(true, isolatedDb)
            }
        }
    }

    @Test
    fun `an empty audit chain is intact`() {
        MigratedPostgres().use { emptyDb ->
            assertNull(PostgresAdminElevationStore(emptyDb.dataSource).verifyChain())
        }
    }

    @Test
    fun `verification is serialized with concurrent appends`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val results = (0 until 4).map { i ->
                pool.submit<Long?> {
                    store.request("concurrent-$i-${UUID.randomUUID()}", request, false, Duration.ofMinutes(5))
                    store.verifyChain()
                }
            }
            results.forEach { assertNull(it.get(30, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun eventCount(id: UUID, event: String): Long = db.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = ? AND event = ?",
        ).use { statement ->
            statement.setObject(1, id)
            statement.setString(2, event)
            statement.executeQuery().use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }

    private fun requestCount(id: UUID): Long = eventCount(id, "REQUEST")

    private fun withFirstAuditRowTampered(assertTamperingDetected: () -> Unit) {
        val (seq, actor) = db.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT seq, actor_subject FROM legal_admin_elevation_log ORDER BY seq LIMIT 1",
                ).use { result ->
                    result.next()
                    result.getLong(1) to result.getString(2)
                }
            }
        }
        setAuditTriggerEnabled(false)
        try {
            updateAuditActor(seq, "someone-else")
            assertTamperingDetected()
        } finally {
            restoreAuditActorAndTrigger(seq, actor)
        }
    }

    private fun restoreAuditActorAndTrigger(seq: Long, actor: String) {
        try {
            updateAuditActor(seq, actor)
        } finally {
            setAuditTriggerEnabled(true)
        }
    }

    private fun updateAuditActor(seq: Long, actor: String) {
        db.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE legal_admin_elevation_log SET actor_subject = ? WHERE seq = ?").use {
                it.setString(1, actor)
                it.setLong(2, seq)
                it.executeUpdate()
            }
        }
    }

    private fun deleteNewestAuditRow(database: MigratedPostgres) {
        database.dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.execute(
                    "DELETE FROM legal_admin_elevation_log WHERE seq = (SELECT max(seq) FROM legal_admin_elevation_log)",
                )
            }
        }
    }

    private fun setAuditTriggerEnabled(enabled: Boolean, database: MigratedPostgres = db) {
        val operation = if (enabled) "ENABLE" else "DISABLE"
        database.dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.execute(
                    "ALTER TABLE legal_admin_elevation_log $operation " +
                        "TRIGGER legal_admin_elevation_log_append_only",
                )
            }
        }
    }

    private fun scalar(sql: String): Long = db.dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }

    companion object {
        private val db = MigratedPostgres()

        @JvmStatic
        @AfterAll
        fun stop() = db.close()
    }
}
