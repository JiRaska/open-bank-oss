// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.kpi

import com.openbank.legalprocess.MigratedPostgres
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** ADR-0397 D8 KPIs against a real, fully migrated Postgres. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LegalKpiQueryTest {
    private val db = MigratedPostgres()
    private val query = LegalKpiQuery(db.dataSource)

    @AfterAll
    fun close() = db.close()

    @Test
    fun `KPIs are measured from the database, read zero on an empty database and follow the rows`() {
        val registry = SimpleMeterRegistry()
        val metrics = LegalKpiMetrics(registry)
        assertNull(metrics.value(LegalKpiMetrics.BACKLOG_ITEMS, "unclassified"), "a gauge existed before measurement")
        assertTrue(registry.meters.isEmpty(), "nothing is registered before the first measurement")

        metrics.record(query.read())
        // Cold start on an empty database: 0, never an EPOCH-derived age.
        LegalBacklogStage.entries.forEach {
            assertEquals(0.0, metrics.value(LegalKpiMetrics.BACKLOG_ITEMS, it.tag))
            assertEquals(0.0, metrics.value(LegalKpiMetrics.BACKLOG_OLDEST_AGE, it.tag))
        }

        inbox(ageHours = 72, extraction = "DRAFT")
        inbox(ageHours = 1, extraction = "MANUAL_REVIEW")
        inbox(ageHours = 5, extraction = "DRAFT", classified = true, restricted = true)
        instrument(revision = 1)
        instrument(revision = 3, restricted = true)

        metrics.record(query.read())
        assertEquals(
            2.0,
            metrics.value(LegalKpiMetrics.BACKLOG_ITEMS, "unclassified"),
            "classified receipt left the stage",
        )
        val age = metrics.value(LegalKpiMetrics.BACKLOG_OLDEST_AGE, "unclassified")!!
        assertTrue(age in 71.0 * 3600..73.0 * 3600, "oldest unclassified age is the 72h receipt, was $age")
        assertEquals(2.0, metrics.value(LegalKpiMetrics.EXTRACTION_RECEIPTS, "draft"))
        assertEquals(1.0, metrics.value(LegalKpiMetrics.EXTRACTION_RECEIPTS, "manual_review"))
        assertEquals(2.0, metrics.value(LegalKpiMetrics.INSTRUMENTS))
        assertEquals(1.0, metrics.value(LegalKpiMetrics.INSTRUMENTS_CORRECTED))

        // Tipping-off: the only tag keys are the closed stage / outcome enums.
        val tagKeys = registry.meters.flatMap { m -> m.id.tags.map { it.key } }.toSet()
        assertEquals(setOf("stage", "outcome"), tagKeys)
        // Exactly the closed enum values: a receipt/case/party id in any tag would break equality.
        val tagValues = registry.meters.flatMap { m -> m.id.tags.map { it.value } }.toSet()
        assertEquals(
            LegalBacklogStage.entries.map { it.tag }.toSet() + setOf("draft", "manual_review"),
            tagValues,
        )
    }

    @Test
    fun `the liveness heartbeat is recorded only after a successful measurement`() {
        var heartbeats = 0
        LegalKpiRun(query, LegalKpiMetrics(null)) { heartbeats++ }.run()
        assertEquals(1, heartbeats)

        val broken = org.postgresql.ds.PGSimpleDataSource().apply { setURL("jdbc:postgresql://127.0.0.1:1/none") }
        val failing = LegalKpiRun(LegalKpiQuery(broken), LegalKpiMetrics(null)) { heartbeats++ }
        org.junit.jupiter.api.assertThrows<Exception> { failing.run() }
        assertEquals(1, heartbeats, "a failed measurement must not record liveness success")
    }

    private fun inbox(
        ageHours: Long,
        extraction: String,
        classified: Boolean = false,
        restricted: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        exec(
            """
            INSERT INTO legal_delivery_inbox (receipt_id, source_namespace, delivery_id, route_country, evidence_id,
                content_sha256, recorded_at)
            VALUES (?, 'isds:test', ?, 'CZ', ?, ?, clock_timestamp() - make_interval(hours => ?))
            """.trimIndent(),
            id,
            id.toString(),
            UUID.randomUUID(),
            "a".repeat(64),
            ageHours.toInt(),
        )
        exec("INSERT INTO legal_inbox_review (receipt_id, extraction_status) VALUES (?, ?)", id, extraction)
        if (classified) {
            exec(
                """
                INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by)
                VALUES (?, ?, ARRAY['CRIMINAL_PROCEEDINGS'], 'triage', 'officer')
                """.trimIndent(),
                id,
                restricted,
            )
        }
        return id
    }

    private fun instrument(revision: Int, restricted: Boolean = false) {
        val case = UUID.randomUUID()
        exec(
            "INSERT INTO legal_case (case_id, reference, restricted, current_revision) VALUES (?, ?, ?, 1)",
            case,
            "REF-$case",
            restricted,
        )
        exec(
            "INSERT INTO legal_instrument (instrument_id, case_id, current_revision) VALUES (?, ?, ?)",
            UUID.randomUUID(),
            case,
            revision,
        )
    }

    private fun exec(sql: String, vararg parameters: Any?) = db.dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            parameters.forEachIndexed { i, p -> s.setObject(i + 1, p) }
            s.executeUpdate()
        }
    }
}
