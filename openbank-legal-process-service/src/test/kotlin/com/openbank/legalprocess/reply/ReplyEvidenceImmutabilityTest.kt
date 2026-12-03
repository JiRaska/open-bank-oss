// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.MigratedPostgres
import com.openbank.legalprocess.worm.EvidenceConflict
import com.openbank.legalprocess.worm.PostgresEvidenceStore
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import java.time.LocalDate

/** WORM at the database layer: every guard is shown refusing, not just present. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReplyEvidenceImmutabilityTest {
    private val db = MigratedPostgres()
    private val store = PostgresEvidenceStore(db.dataSource)
    private val retain = LocalDate.parse("2036-12-31")

    @AfterAll
    fun close() = db.close()

    @Test
    fun `a WORM object is idempotent for the same bytes and refuses different bytes`() {
        val stored = store.put("replies/a/request.xml", "one".toByteArray(), retain)
        assertEquals(stored, store.put("replies/a/request.xml", "one".toByteArray(), retain))
        assertThrows<EvidenceConflict> { store.put("replies/a/request.xml", "two".toByteArray(), retain) }
        assertArrayEquals("one".toByteArray(), store.get("replies/a/request.xml", stored.sha256))
        assertThrows<IllegalStateException> { store.get("replies/a/request.xml", "0".repeat(64)) }
    }

    @Test
    fun `UPDATE DELETE and TRUNCATE are refused on every evidence table`() {
        store.put("replies/b/request.xml", "evidence".toByteArray(), retain)
        refused("UPDATE legal_worm_blob SET content = 'x'::bytea WHERE object_key = 'replies/b/request.xml'")
        refused("DELETE FROM legal_worm_blob WHERE object_key = 'replies/b/request.xml'")
        truncateRefusedIndividually()
        for (table in listOf(
            "legal_reply_attachment",
            "legal_reply_send_attempt",
            "legal_reply_delivery_event",
            "legal_reply_audit",
            "legal_receipt_classification",
            "legal_worm_object",
            "legal_isds_evidence",
            "legal_delivery_inbox",
        )) {
            assertTrue(trigger(table), "$table has no append-only trigger")
        }
        // The triggers above are not decorative: the same statement succeeds once one is dropped.
        db.dataSource.connection.use { c ->
            c.autoCommit = false
            c.createStatement().use {
                it.execute("DROP TRIGGER legal_worm_blob_append_only ON legal_worm_blob")
                assertEquals(
                    1,
                    it.executeUpdate("DELETE FROM legal_worm_blob WHERE object_key = 'replies/b/request.xml'"),
                )
            }
            c.rollback()
        }
        refused("DELETE FROM legal_worm_blob WHERE object_key = 'replies/b/request.xml'")
    }

    /**
     * Each evidence table on its own, without CASCADE. Foreign keys would refuse a TRUNCATE of a
     * referenced table before any trigger runs, which would make this test pass with no trigger at
     * all; so the keys are dropped inside a rolled-back transaction and only the trigger is left.
     */
    private fun truncateRefusedIndividually() = db.dataSource.connection.use { c ->
        c.autoCommit = false
        c.createStatement().use { st ->
            st.execute(
                """
                DO $$ DECLARE k record; BEGIN
                  FOR k IN SELECT conrelid::regclass AS t, conname FROM pg_constraint WHERE contype = 'f' LOOP
                    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', k.t, k.conname);
                  END LOOP;
                END $$
                """.trimIndent(),
            )
            for (table in EVIDENCE_TABLES) {
                val savepoint = c.setSavepoint()
                val failure = assertThrows<PSQLException>(table) { st.execute("TRUNCATE $table") }
                assertTrue(failure.message!!.contains("cannot be truncated"), "$table: ${failure.message}")
                c.rollback(savepoint)
            }
            // Control: with the trigger gone the same statement succeeds, so the refusal above is the trigger's.
            st.execute("DROP TRIGGER legal_reply_audit_no_truncate ON legal_reply_audit")
            st.execute("TRUNCATE legal_reply_audit")
        }
        c.rollback()
    }

    private fun refused(sql: String) {
        assertThrows<PSQLException>(sql) {
            db.dataSource.connection.use { c -> c.createStatement().use { it.execute(sql) } }
        }
    }

    private fun trigger(table: String): Boolean = db.scalar<Long>(
        "SELECT count(*) FROM pg_trigger WHERE tgrelid = ?::regclass AND tgname LIKE '%append_only'",
        table,
    )!! > 0

    private companion object {
        val EVIDENCE_TABLES = listOf(
            "legal_worm_blob",
            "legal_worm_object",
            "legal_reply",
            "legal_reply_attachment",
            "legal_reply_send_attempt",
            "legal_reply_delivery_event",
            "legal_reply_audit",
            "legal_receipt_classification",
            "legal_isds_evidence",
            "legal_delivery_inbox",
            "legal_inbox_audit",
            "legal_inbox_access_audit",
        )
    }
}
