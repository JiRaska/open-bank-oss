// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.openbank.legalprocess.reply.sha256Hex
import com.openbank.legalprocess.worm.PostgresEvidenceStore
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.postgresql.ds.PGSimpleDataSource
import org.postgresql.util.PSQLException
import org.testcontainers.postgresql.PostgreSQLContainer
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresLegalCaseStoreTest {
    private val postgres = PostgreSQLContainer("postgres:18.6-alpine").also { it.start() }
    private val dataSource = PGSimpleDataSource().apply {
        setURL(postgres.jdbcUrl)
        user = postgres.username
        password = postgres.password
    }
    private val evidence = PostgresEvidenceStore(dataSource)
    private val store = PostgresLegalCaseStore(dataSource, evidence)

    init {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                MIGRATIONS.forEach { name ->
                    statement.execute(requireNotNull(javaClass.getResource("/db/migration/$name")).readText())
                }
            }
        }
    }

    @AfterAll
    fun close() = postgres.stop()

    @Test
    fun `create and revise reject absent evidence and digest mismatch using the real store adapter`() {
        val absent = command("ABSENT-EVIDENCE").instrument.copy(evidenceReference = "evidence/absent.zfo")
        assertThrows<IllegalArgumentException> {
            store.create(actor(), CreateLegalCase("ABSENT-EVIDENCE", false, absent))
        }

        evidence.put("evidence/foreign.zfo", byteArrayOf(9, 8, 7), LocalDate.now().plusYears(1))
        val foreign = command("FOREIGN-EVIDENCE").instrument.copy(evidenceReference = "evidence/foreign.zfo")
        assertThrows<IllegalArgumentException> {
            store.create(actor(), CreateLegalCase("FOREIGN-EVIDENCE", false, foreign))
        }

        val created = create(reference = "REVISE-EVIDENCE")
        val instrumentId = created.instruments.single().instrumentId
        assertThrows<IllegalArgumentException> {
            store.reviseInstrument(created.caseId, instrumentId, actor(), 1, absent)
        }
        assertThrows<IllegalArgumentException> {
            store.reviseInstrument(created.caseId, instrumentId, actor(), 1, foreign)
        }
        assertEquals(1, store.detail(created.caseId, actor()).revision)
    }

    @Test
    fun `created durable case and instrument identifiers use UUIDv7`() {
        val created = create()

        assertEquals(7, created.caseId.version())
        assertEquals(7, created.instruments.single().instrumentId.version())
    }

    @Test
    fun `concurrent assignments produce exactly one success one conflict and one revision`() {
        val created = create()
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val results = listOf("team-a", "team-b").map { assignee ->
            pool.submit<Result<LegalCaseView>> {
                start.await()
                runCatching { store.assign(created.caseId, actor("actor-$assignee"), 1, assignee) }
            }
        }
        start.countDown()
        val outcomes = results.map { it.get(20, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(1, outcomes.count { it.isSuccess })
        assertEquals(1, outcomes.count { it.exceptionOrNull() is LegalCaseConflict })
        assertEquals(2, store.detail(created.caseId, actor()).revision)
        assertEquals(2, count("SELECT count(*) FROM legal_case_revision WHERE case_id = ?", created.caseId))
    }

    @Test
    fun `same digest replay is idempotent but changed digest and stale revisions conflict`() {
        val created = create()
        val instrument = created.instruments.single()
        val next = snapshot(evidenceReference = "evidence/notice-2.zfo")

        val revised = store.reviseInstrument(created.caseId, instrument.instrumentId, actor(), 1, next)
        assertEquals(2, revised.revision)
        assertEquals(
            revised.digest,
            store.reviseInstrument(created.caseId, instrument.instrumentId, actor(), 1, next).digest,
        )
        assertEquals(
            2,
            count("SELECT count(*) FROM legal_instrument_revision WHERE instrument_id = ?", instrument.instrumentId),
        )
        assertThrows<LegalCaseConflict> {
            store.reviseInstrument(
                created.caseId,
                instrument.instrumentId,
                actor(),
                1,
                next.copy(authorityReference = "DIFFERENT"),
            )
        }
        assertThrows<LegalCaseConflict> {
            store.reviseInstrument(created.caseId, instrument.instrumentId, actor(), 0, next)
        }

        store.assign(created.caseId, actor(), 1, "legal-team")
        assertEquals(2, store.assign(created.caseId, actor(), 1, "legal-team").revision)
        assertThrows<LegalCaseConflict> { store.assign(created.caseId, actor(), 1, "other-team") }
        assertThrows<LegalCaseConflict> { store.assign(created.caseId, actor(), 0, "legal-team") }
    }

    @Test
    fun `failed audit rolls back its business rows and foreign keys forbid orphan audit`() {
        dataSource.connection.use { db ->
            db.createStatement().use { sql ->
                sql.execute(
                    """
                    CREATE FUNCTION reject_case_audit() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN RAISE EXCEPTION 'forced audit failure'; END;
                    ${'$'}${'$'}
                    """.trimIndent(),
                )
                sql.execute(
                    "CREATE TRIGGER reject_case_audit BEFORE INSERT ON legal_case_audit " +
                        "FOR EACH ROW WHEN (NEW.actor_subject = 'rollback-test') EXECUTE FUNCTION reject_case_audit()",
                )
            }
        }

        assertThrows<PSQLException> { store.create(actor("rollback-test"), command("ROLLBACK-1")) }
        assertEquals(0, count("SELECT count(*) FROM legal_case WHERE reference = 'ROLLBACK-1'"))
        assertEquals(0, count("SELECT count(*) FROM legal_case_audit WHERE actor_subject = 'rollback-test'"))
        assertThrows<PSQLException> {
            dataSource.connection.use { db ->
                db.prepareStatement(
                    "INSERT INTO legal_case_audit (case_id, actor_subject, action) VALUES (?, 'orphan', 'READ_DETAIL')",
                ).use { sql ->
                    sql.setObject(1, UUID.randomUUID())
                    sql.executeUpdate()
                }
            }
        }
    }

    @Test
    fun `database refuses updates deletes and truncation of revision and audit history`() {
        val created = create()
        val instrument = created.instruments.single()
        listOf(
            "UPDATE legal_case_revision SET assignee = 'changed' WHERE case_id = '${created.caseId}'",
            "DELETE FROM legal_case_revision WHERE case_id = '${created.caseId}'",
            "TRUNCATE legal_case_revision",
            "UPDATE legal_instrument_revision SET evidence_digest = '${"b".repeat(
                64,
            )}' WHERE instrument_id = '${instrument.instrumentId}'",
            "DELETE FROM legal_instrument_revision WHERE instrument_id = '${instrument.instrumentId}'",
            "TRUNCATE legal_instrument_revision",
            "UPDATE legal_case_audit SET actor_subject = 'changed' WHERE case_id = '${created.caseId}'",
            "DELETE FROM legal_case_audit WHERE case_id = '${created.caseId}'",
            "TRUNCATE legal_case_audit",
        ).forEach { sql ->
            assertThrows<PSQLException>(sql) {
                dataSource.connection.use { db -> db.createStatement().use { it.execute(sql) } }
            }
        }
    }

    @Test
    fun `restricted cases are absent without clearance and denial writes no identifying audit`() {
        val created = create(restricted = true, reference = "RESTRICTED-1")
        assertThrows<LegalCaseMissing> { store.detail(created.caseId, actor(clearance = false)) }
        assertThrows<LegalCaseMissing> { store.timeline(created.caseId, actor(clearance = false)) }
        assertTrue(store.list(actor(clearance = false), 0).items.none { it.caseId == created.caseId })
        assertEquals(created.caseId, store.detail(created.caseId, actor("cleared", clearance = true)).caseId)
        assertEquals(
            0,
            count(
                "SELECT count(*) FROM legal_case_audit WHERE case_id = ? AND action IN ('READ_DETAIL', 'READ_TIMELINE') AND actor_subject = 'uncleared'",
                created.caseId,
            ),
        )
    }

    @Test
    fun `detail waits for concurrent assignment and returns its committed revision`() {
        val created = create()
        val updated = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val writerStore = PostgresLegalCaseStore(pausingAfterUpdate("UPDATE legal_case SET", updated, commit), evidence)
        val writer = pool.submit<LegalCaseView> {
            writerStore.assign(created.caseId, actor("writer"), 1, "legal-team")
        }
        try {
            assertTrue(updated.await(10, TimeUnit.SECONDS), "Assignment did not reach its uncommitted update")
            val reader = pool.submit<LegalCaseView> {
                try {
                    store.detail(created.caseId, actor("reader"))
                } finally {
                    returned.countDown()
                }
            }
            assertFalse(
                returned.await(500, TimeUnit.MILLISECONDS),
                "Detail returned while the assignment held the case lock",
            )
            commit.countDown()
            val detail = reader.get(10, TimeUnit.SECONDS)
            assertEquals(2, detail.revision)
            assertEquals("legal-team", detail.assignee)
            assertEquals(2, writer.get(10, TimeUnit.SECONDS).revision)
        } finally {
            commit.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `timeline waits for concurrent instrument revision and returns one committed snapshot`() {
        val created = create()
        val instrumentId = created.instruments.single().instrumentId
        val updated = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val writerStore =
            PostgresLegalCaseStore(pausingAfterUpdate("UPDATE legal_instrument SET", updated, commit), evidence)
        val writer = pool.submit<LegalInstrumentRevisionView> {
            writerStore.reviseInstrument(
                created.caseId,
                instrumentId,
                actor("writer"),
                1,
                snapshot(evidenceReference = "evidence/notice-2.zfo"),
            )
        }
        try {
            assertTrue(updated.await(10, TimeUnit.SECONDS), "Revision did not reach its uncommitted update")
            val reader = pool.submit<LegalCaseTimeline> {
                try {
                    store.timeline(created.caseId, actor("reader"))
                } finally {
                    returned.countDown()
                }
            }
            assertFalse(
                returned.await(500, TimeUnit.MILLISECONDS),
                "Timeline returned while the revision held the case lock",
            )
            commit.countDown()
            val timeline = reader.get(10, TimeUnit.SECONDS)
            assertEquals(2, timeline.case.instruments.single().revision)
            assertEquals(2, timeline.instrumentRevisions.size)
            assertEquals(setOf(1, 2), timeline.instrumentRevisions.map { it.revision }.toSet())
            assertEquals(2, writer.get(10, TimeUnit.SECONDS).revision)
        } finally {
            commit.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `timeline binds every review to case revision subject evidence and pack`() {
        val created = create()
        val timeline = store.timeline(created.caseId, actor())
        val revision = timeline.instrumentRevisions.single()

        assertEquals(VerificationStatus.REVIEW_REQUIRED, revision.verification.status)
        assertEquals(created.caseId, revision.verification.caseId)
        assertEquals(revision.instrumentId, revision.verification.instrumentId)
        assertEquals(revision.revision, revision.verification.revision)
        assertEquals(revision.snapshot.subjectPartyId, revision.verification.subjectPartyId)
        assertEquals(revision.snapshot.evidenceDigest, revision.verification.evidenceDigest)
        assertEquals(revision.snapshot.packRevision, revision.verification.packRevision)
        assertTrue(timeline.audit.any { it.action == LegalCaseAuditAction.READ_TIMELINE })
    }

    private fun create(restricted: Boolean = false, reference: String = "CASE-${UUID.randomUUID()}") =
        store.create(actor(), command(reference, restricted))

    private fun command(reference: String, restricted: Boolean = false) = CreateLegalCase(
        reference = reference,
        restricted = restricted,
        instrument = snapshot(),
    )

    private fun snapshot(evidenceReference: String = "evidence/notice-1.zfo") = LegalInstrumentSnapshot(
        kind = LegalInstrumentKind.ENFORCEMENT,
        jurisdiction = "CZ",
        subjectPartyId = UUID.randomUUID(),
        issuedAt = Instant.parse("2026-12-01T08:00:00Z"),
        servedAt = Instant.parse("2026-12-02T09:00:00Z"),
        publishedAt = null,
        triggerAt = Instant.parse("2026-12-02T09:00:00Z"),
        knownAt = Instant.parse("2026-12-03T10:00:00Z"),
        authorityReference = "EX-2026-1",
        evidenceReference = evidenceReference,
        evidenceDigest = sha256Hex(EVIDENCE_BYTES),
        packRevision = "cz-2026.1",
        reviewData = mapOf("authorityReference" to "EX-2026-1", "requestedScope" to "ACCOUNT_BALANCE"),
    ).also {
        evidence.put(evidenceReference, EVIDENCE_BYTES, LocalDate.now().plusYears(1))
    }

    private fun actor(subject: String = "uncleared", clearance: Boolean = false) =
        LegalCaseActor(subject = subject, restrictedClearance = clearance)

    private fun pausingAfterUpdate(prefix: String, updated: CountDownLatch, commit: CountDownLatch): DataSource =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DataSource::class.java)) { _, method, arguments ->
            val result = invoke(dataSource, method, arguments)
            if (method.name == "getConnection") {
                val connection = result as Connection
                Proxy.newProxyInstance(
                    javaClass.classLoader,
                    arrayOf(Connection::class.java),
                ) { _, connectionMethod, args ->
                    val connectionResult = invoke(connection, connectionMethod, args)
                    if (connectionMethod.name == "prepareStatement") {
                        val statement = connectionResult as PreparedStatement
                        val sql = args[0] as String
                        Proxy.newProxyInstance(
                            javaClass.classLoader,
                            arrayOf(PreparedStatement::class.java),
                        ) { _, statementMethod, statementArgs ->
                            val statementResult = invoke(statement, statementMethod, statementArgs)
                            if (statementMethod.name == "executeUpdate" && sql.startsWith(prefix)) {
                                updated.countDown()
                                check(commit.await(10, TimeUnit.SECONDS)) { "Writer was not released" }
                            }
                            statementResult
                        }
                    } else {
                        connectionResult
                    }
                }
            } else {
                result
            }
        } as DataSource

    private fun invoke(target: Any, method: Method, arguments: Array<out Any?>?): Any? = try {
        method.invoke(target, *(arguments.orEmpty()))
    } catch (failure: InvocationTargetException) {
        throw failure.targetException
    }

    private fun count(sql: String, vararg parameters: Any): Long = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { row ->
                check(row.next())
                row.getLong(1)
            }
        }
    }

    private companion object {
        val EVIDENCE_BYTES = byteArrayOf(1, 2, 3)
        val MIGRATIONS = listOf(
            "V1__legal_delivery_inbox.sql",
            "V2__isds_signed_evidence.sql",
            "V3__legal_inbox_review.sql",
            "V4__isds_poll_history.sql",
            "V5__isds_verification_delivery_tracking.sql",
            "V6__legal_reply_outbound.sql",
            "V7__court_notice_attestation.sql",
            "V8__legal_case_core.sql",
        )
    }
}
