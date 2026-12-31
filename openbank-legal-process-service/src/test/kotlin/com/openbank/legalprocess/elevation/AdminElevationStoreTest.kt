// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.MigratedPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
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
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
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
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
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
    fun `a pending request can be decided until just before 60 minutes and never from then on`() {
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
        val requested = Instant.parse("2026-12-18T10:00:00Z")
        val tag = UUID.randomUUID()
        store.clock = fixed(requested)
        val (inTime, lateApproval, lateRejection) = listOf("in-time", "late-approval", "late-rejection").map {
            store.request("$it-$tag", request, requireApproval = true, ttl = Duration.ofMinutes(5))
        }
        fun inbox() = store.pending(ordinaryApproval = true).map { it.id }.filter {
            it in
                setOf(inTime.id, lateApproval.id, lateRejection.id)
        }

        store.clock = fixed(requested.plus(PENDING_TTL).minusMillis(1))
        assertEquals(3, inbox().size)
        assertEquals(ElevationStatus.ACTIVE, store.approve(inTime.id, "checker", Duration.ofMinutes(5)).status)

        store.clock = fixed(requested.plus(PENDING_TTL))
        assertEquals(emptyList<UUID>(), inbox(), "an expired request leaves the inbox before anyone closes it")
        assertThrows(ElevationConflictException::class.java) {
            store.approve(lateApproval.id, "checker", Duration.ofMinutes(5))
        }
        assertThrows(ElevationConflictException::class.java) { store.reject(lateRejection.id, "checker", true) }
        listOf(lateApproval, lateRejection).forEach {
            assertNull(store.live(it.subject))
            assertEquals(1L, expiredByTheSystem(it.id), "the refusal also closed it, and that committed")
            assertEquals(0L, eventCount(it.id, "APPROVED") + eventCount(it.id, "REJECTED"))
        }
        assertNull(store.verifyChain())
    }

    @Test
    fun `an expired pending request does not block a new one, an unexpired one does`() {
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
        val requested = Instant.parse("2026-12-18T10:00:00Z")
        val subject = "again-${UUID.randomUUID()}"
        store.clock = fixed(requested)
        val first = store.request(subject, request, requireApproval = true, ttl = Duration.ofMinutes(5))

        store.clock = fixed(requested.plus(PENDING_TTL).minusMillis(1))
        assertThrows(ElevationConflictException::class.java) {
            store.request(subject, request, requireApproval = true, ttl = Duration.ofMinutes(5))
        }
        store.clock = fixed(requested.plus(PENDING_TTL))
        val second = store.request(subject, request, requireApproval = true, ttl = Duration.ofMinutes(5))

        assertEquals(1L, expiredByTheSystem(first.id))
        assertEquals(second.id, store.current(subject)?.id)
        assertNull(store.verifyChain())
    }

    private fun fixed(at: Instant) = java.time.Clock.fixed(at, java.time.ZoneOffset.UTC)

    private fun expiredByTheSystem(id: UUID): Long = scalar(
        "SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = '$id' " +
            "AND event = 'ENDED' AND actor_subject = 'system:expiry'",
    )

    @Test
    fun `final request admission is linearized with revocation and expiry`() {
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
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
    fun `a use under a pending or ended elevation is refused and changes nothing`() {
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
        val subject = "not-live-${UUID.randomUUID()}"
        val pending = store.request(subject, request, requireApproval = true, ttl = Duration.ofMinutes(5))

        assertNull(store.recordRemoteUse(pending.id, subject, "account-service", "POST", "/x"))
        assertEquals(0L, requestCount(pending.id))
        assertEquals(ElevationStatus.PENDING_APPROVAL, store.current(subject)?.status, "still waiting for its approver")

        store.end(subject)
        assertNull(store.recordRemoteUse(pending.id, subject, "account-service", "POST", "/x"))
        assertEquals(0L, requestCount(pending.id))
        assertEquals(1L, eventCount(pending.id, "ENDED"), "the end is recorded once")
        assertNull(store.verifyChain())
    }

    @Test
    fun `a request verified before its grant was narrowed is refused`() {
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
        val subject = "narrowed-${UUID.randomUUID()}"
        val writing = request.copy(access = ElevationAccess.WRITE)
        val granted = store.request(subject, writing, requireApproval = false, ttl = Duration.ofMinutes(5))
        val verified = store.live(subject)!!
        db.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE legal_admin_elevation SET access = 'READ' WHERE elevation_id = ?").use {
                it.setObject(1, granted.id)
                it.executeUpdate()
            }
        }

        assertFalse(store.recordUse(verified, subject, "POST", "/api/v1/legal-cases"))
        assertEquals(0L, requestCount(granted.id))
        assertTrue(store.recordUse(store.live(subject)!!, subject, "GET", "/api/v1/legal-cases"), "READ still works")
        store.end(subject)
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
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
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
            val store = PostgresAdminElevationStore(isolatedDb.dataSource, TestExternalAnchor(isolatedDb))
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
    fun `rewriting both local audit tables does not legitimize tail deletion`() {
        MigratedPostgres().use { isolatedDb ->
            val store = PostgresAdminElevationStore(isolatedDb.dataSource, TestExternalAnchor(isolatedDb))
            store.request("both-tables-tamper", request, requireApproval = false, ttl = Duration.ofMinutes(5))

            setAuditTriggerEnabled(false, isolatedDb)
            try {
                deleteNewestAuditRow(isolatedDb)
                resetChainHeadToLogTail(isolatedDb)
                assertNotNull(store.verifyChain())
            } finally {
                setAuditTriggerEnabled(true, isolatedDb)
            }
        }
    }

    @Test
    fun `legacy pre-seed truncation is not legitimized by migration`() {
        MigratedPostgres(MigratedPostgres.MIGRATIONS.take(12)).use { legacyDb ->
            val elevationId = insertLegacyElevation(legacyDb)
            val firstHash = insertLegacyAuditRow(legacyDb, elevationId, "REQUESTED", GENESIS, 0)
            insertLegacyAuditRow(legacyDb, elevationId, "GRANTED", firstHash, 1)
            setAuditTriggerEnabled(false, legacyDb)
            deleteNewestAuditRow(legacyDb)
            applyMigration(legacyDb, "V13__admin_elevation_chain_head.sql")
            // The current reader expects V16's and V17's columns; adding them leaves legacy hashes unchanged.
            applyMigration(legacyDb, "V16__admin_elevation_requester_and_reject.sql")
            applyMigration(legacyDb, "V17__admin_elevation_restricted_scope.sql")
            applyMigration(legacyDb, "V18__admin_elevation_single_case.sql")

            assertNotNull(PostgresAdminElevationStore(legacyDb.dataSource) { null }.verifyChain())
        }
    }

    @Suppress("NestedBlockDepth")
    @Test
    fun `audit append and external commitment share one database transaction`() {
        MigratedPostgres().use { isolatedDb ->
            val store = PostgresAdminElevationStore(isolatedDb.dataSource, TestExternalAnchor(isolatedDb))
            val elevation = store.request("atomic-anchor", request, false, Duration.ofMinutes(5))

            isolatedDb.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """
                    SELECT count(*) FROM legal_admin_elevation_log log
                    JOIN legal_admin_elevation_anchor_outbox outbox ON outbox.seq = log.seq
                      AND outbox.hash = log.record_hash
                    WHERE log.elevation_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, elevation.id)
                    statement.executeQuery().use { result ->
                        result.next()
                        assertEquals(2L, result.getLong(1))
                    }
                }
            }
        }
    }

    @Test
    fun `an append that rolls back leaves no gap for the external anchor`() {
        MigratedPostgres().use { isolatedDb ->
            val store = PostgresAdminElevationStore(isolatedDb.dataSource, TestExternalAnchor(isolatedDb))
            store.request("before-failure", request, requireApproval = false, ttl = Duration.ofMinutes(5))
            // Fails AFTER the log row was inserted, so anything the insert allocated is rolled back.
            isolatedDb.execute("ALTER TABLE legal_admin_elevation_anchor_outbox ADD CONSTRAINT refuse CHECK (seq < 3)")
            assertThrows(SQLException::class.java) {
                store.request("failed", request, requireApproval = false, ttl = Duration.ofMinutes(5))
            }
            isolatedDb.execute("ALTER TABLE legal_admin_elevation_anchor_outbox DROP CONSTRAINT refuse")
            store.request("after-failure", request, requireApproval = false, ttl = Duration.ofMinutes(5))

            assertEquals(listOf(1L, 2L, 3L, 4L), acceptedByAnchor(isolatedDb))
            assertNull(store.verifyChain())
        }
    }

    /** Applies audit-service's acceptance rule (next sequence, matching previous hash) to the real payloads. */
    private fun acceptedByAnchor(database: MigratedPostgres): List<Long> = database.dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT payload FROM legal_admin_elevation_anchor_outbox ORDER BY seq").use { rows ->
                var head = 0L to GENESIS
                buildList {
                    while (rows.next()) {
                        val link = jacksonObjectMapper().readTree(rows.getString(1))
                        if (link["seq"].asLong() != head.first + 1 || link["prevHash"].asText() != head.second) break
                        head = link["seq"].asLong() to link["hash"].asText()
                        add(head.first)
                    }
                }
            }
        }
    }

    private fun MigratedPostgres.execute(sql: String) = dataSource.connection.use { connection ->
        connection.createStatement().use { it.execute(sql) }
    }

    @Test
    fun `an empty audit chain is intact`() {
        MigratedPostgres().use { emptyDb ->
            assertNull(PostgresAdminElevationStore(emptyDb.dataSource, TestExternalAnchor(emptyDb)).verifyChain())
        }
    }

    @Test
    fun `verification is serialized with concurrent appends`() {
        val store = PostgresAdminElevationStore(db.dataSource, TestExternalAnchor(db))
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

    private fun resetChainHeadToLogTail(database: MigratedPostgres) {
        database.dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    """
                    UPDATE legal_admin_elevation_chain_head
                    SET last_seq = log.seq, last_hash = log.record_hash
                    FROM (SELECT seq, record_hash FROM legal_admin_elevation_log ORDER BY seq DESC LIMIT 1) AS log
                    WHERE singleton = TRUE
                    """.trimIndent(),
                )
            }
        }
    }

    private fun insertLegacyElevation(database: MigratedPostgres): UUID {
        val id = UUID.randomUUID()
        database.dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO legal_admin_elevation
                  (elevation_id, subject, roles, access, reason, ticket_ref, status, requested_at, granted_at, expires_at)
                VALUES (?, 'legacy', ARRAY['ROLE_LEGAL_APPROVER'], 'READ', ?, '#18805', 'ACTIVE', ?, ?, ?)
                """.trimIndent(),
            ).use {
                it.setObject(1, id)
                it.setString(2, request.reason)
                it.setTimestamp(3, Timestamp.from(LEGACY_BASE))
                it.setTimestamp(4, Timestamp.from(LEGACY_BASE))
                it.setTimestamp(5, Timestamp.from(LEGACY_EXPIRY))
                it.executeUpdate()
            }
        }
        return id
    }

    private fun insertLegacyAuditRow(
        database: MigratedPostgres,
        elevationId: UUID,
        event: String,
        previousHash: String,
        offsetSeconds: Long,
    ): String {
        val recordedAt = LEGACY_BASE.plusSeconds(offsetSeconds)
        val recordHash = legacyHash(
            previousHash,
            listOf(
                elevationId.toString(), event, "legacy", "", "", "ROLE_LEGAL_APPROVER", "READ",
                request.reason, "#18805", LEGACY_EXPIRY.toString(), recordedAt.toString(),
            ),
        )
        database.dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO legal_admin_elevation_log
                  (seq, elevation_id, event, actor_subject, roles, access, reason, ticket_ref, expires_at,
                   recorded_at, prev_hash, record_hash)
                VALUES ((SELECT COALESCE(max(seq), 0) + 1 FROM legal_admin_elevation_log), ?, ?, 'legacy',
                        ARRAY['ROLE_LEGAL_APPROVER'], 'READ', ?, '#18805', ?, ?, ?, ?)
                """.trimIndent(),
            ).use {
                it.setObject(1, elevationId)
                it.setString(2, event)
                it.setString(3, request.reason)
                it.setTimestamp(4, Timestamp.from(LEGACY_EXPIRY))
                it.setTimestamp(5, Timestamp.from(recordedAt))
                it.setString(6, previousHash)
                it.setString(7, recordHash)
                it.executeUpdate()
            }
        }
        return recordHash
    }

    private fun applyMigration(database: MigratedPostgres, name: String) {
        val sql = checkNotNull(MigratedPostgres::class.java.getResource("/db/migration/$name")).readText()
        database.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun legacyHash(previousHash: String, fields: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(previousHash.toByteArray(Charsets.UTF_8))
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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
        private val LEGACY_BASE: Instant = Instant.parse("2026-01-01T00:00:00Z")
        private val LEGACY_EXPIRY: Instant = LEGACY_BASE.plus(Duration.ofHours(1))
        private val GENESIS = "0".repeat(64)
        private val db = MigratedPostgres()

        @JvmStatic
        @AfterAll
        fun stop() = db.close()
    }
}

/** Simulates the independently stored audit-service watermark from delivered outbox commitments. */
private class TestExternalAnchor(private val database: MigratedPostgres) : AdminElevationAnchorReader {
    @Suppress("NestedBlockDepth")
    override fun head(): AdminElevationAnchor? = database.dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT seq, hash FROM legal_admin_elevation_anchor_outbox ORDER BY seq DESC LIMIT 1",
            ).use { result ->
                if (result.next()) AdminElevationAnchor(result.getLong(1), result.getString(2)) else null
            }
        }
    }
}
