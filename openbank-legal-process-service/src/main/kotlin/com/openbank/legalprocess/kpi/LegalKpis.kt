// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// JDBC column positions in LegalKpiQuery.read, as in ReplySla.
@file:Suppress("MagicNumber")

package com.openbank.legalprocess.kpi

import com.openbank.legalprocess.isds.query
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/** Closed set of work-queue stages. Never a case, receipt, party, basis or authority. */
enum class LegalBacklogStage(val tag: String) {
    /** Received, no classification and no reply yet. Age from receipt. */
    UNCLASSIFIED("unclassified"),

    /** A reply draft awaiting four-eyes approval. Age from draft creation. */
    REPLY_DRAFT("reply_draft"),

    /** An approved reply not yet accepted by ISDS. Age from approval. */
    REPLY_APPROVED("reply_approved"),
}

/** One measurement of the ADR-0397 D8 KPIs available in this service's own database. */
data class LegalKpiReading(
    val backlogItems: Map<LegalBacklogStage, Long>,
    val backlogOldestAgeSeconds: Map<LegalBacklogStage, Double>,
    val extractionDraft: Long,
    val extractionManualReview: Long,
    val instruments: Long,
    val instrumentsCorrected: Long,
)

/**
 * ADR-0397 D8 KPIs, measured from the database (at startup and every 5 minutes) — never seeded.
 * Gauges exist only after the first measurement and read 0 for an empty queue, so a cold pod
 * reports the real backlog, never an Instant.EPOCH "decades" age.
 *
 * Tipping-off: every value is an aggregate over ALL rows, restricted ones included and not
 * distinguished. The only tag is the closed [LegalBacklogStage] / extraction outcome enum.
 */
class LegalKpiMetrics(private val registry: MeterRegistry?) {
    private val gauges = ConcurrentHashMap<Pair<String, String?>, AtomicReference<Double>>()

    fun record(reading: LegalKpiReading) {
        LegalBacklogStage.entries.forEach { stage ->
            gauge(BACKLOG_ITEMS, "stage", stage.tag, (reading.backlogItems[stage] ?: 0L).toDouble())
            gauge(BACKLOG_OLDEST_AGE, "stage", stage.tag, reading.backlogOldestAgeSeconds[stage] ?: 0.0)
        }
        gauge(EXTRACTION_RECEIPTS, "outcome", "draft", reading.extractionDraft.toDouble())
        gauge(EXTRACTION_RECEIPTS, "outcome", "manual_review", reading.extractionManualReview.toDouble())
        gauge(INSTRUMENTS, null, null, reading.instruments.toDouble())
        gauge(INSTRUMENTS_CORRECTED, null, null, reading.instrumentsCorrected.toDouble())
    }

    internal fun value(name: String, tagValue: String? = null): Double? = gauges[name to tagValue]?.get()

    private fun gauge(name: String, tagKey: String?, tagValue: String?, value: Double) {
        val holder = gauges.computeIfAbsent(name to tagValue) {
            AtomicReference(value).also { ref ->
                registry?.let {
                    val builder = Gauge.builder(name, ref) { r -> r.get() }.strongReference(true)
                    if (tagKey != null) builder.tag(tagKey, tagValue!!)
                    builder.register(it)
                }
            }
        }
        holder.set(value)
    }

    companion object {
        const val BACKLOG_ITEMS = "openbank.legal.backlog.items"
        const val BACKLOG_OLDEST_AGE = "openbank.legal.backlog.oldest.age.seconds"

        /** Straight-through rate = draft / (draft + manual_review): extraction needed no human rescue. */
        const val EXTRACTION_RECEIPTS = "openbank.legal.extraction.receipts"

        /** Extraction corrections: instruments whose reviewed data was revised after first capture. */
        const val INSTRUMENTS = "openbank.legal.instruments"
        const val INSTRUMENTS_CORRECTED = "openbank.legal.instruments.corrected"
    }
}

/** Reads the KPIs from Postgres in one statement. */
class LegalKpiQuery(private val source: DataSource) {
    fun read(): LegalKpiReading = source.connection.use { db ->
        db.query(SQL) {
            check(next())
            val items = mapOf(
                LegalBacklogStage.UNCLASSIFIED to getLong(1),
                LegalBacklogStage.REPLY_DRAFT to getLong(3),
                LegalBacklogStage.REPLY_APPROVED to getLong(5),
            )
            val ages = mapOf(
                LegalBacklogStage.UNCLASSIFIED to getDouble(2),
                LegalBacklogStage.REPLY_DRAFT to getDouble(4),
                LegalBacklogStage.REPLY_APPROVED to getDouble(6),
            )
            LegalKpiReading(items, ages, getLong(7), getLong(8), getLong(9), getLong(10))
        }
    }

    private companion object {
        val SQL =
            """
            WITH unclassified AS (
              SELECT i.recorded_at FROM legal_delivery_inbox i
              WHERE NOT EXISTS (SELECT 1 FROM legal_receipt_classification c WHERE c.receipt_id = i.receipt_id)
                AND NOT EXISTS (SELECT 1 FROM legal_reply r WHERE r.receipt_id = i.receipt_id)
            )
            SELECT
              (SELECT count(*) FROM unclassified),
              COALESCE((SELECT extract(epoch FROM clock_timestamp() - min(recorded_at)) FROM unclassified), 0),
              (SELECT count(*) FROM legal_reply WHERE status = 'DRAFT'),
              COALESCE((SELECT extract(epoch FROM clock_timestamp() - min(created_at))
                 FROM legal_reply WHERE status = 'DRAFT'), 0),
              (SELECT count(*) FROM legal_reply WHERE status = 'APPROVED'),
              COALESCE((SELECT extract(epoch FROM clock_timestamp() - min(approved_at))
                 FROM legal_reply WHERE status = 'APPROVED'), 0),
              (SELECT count(*) FROM legal_inbox_review WHERE extraction_status = 'DRAFT'),
              (SELECT count(*) FROM legal_inbox_review WHERE extraction_status = 'MANUAL_REVIEW'),
              (SELECT count(*) FROM legal_instrument),
              (SELECT count(*) FROM legal_instrument WHERE current_revision > 1)
            """.trimIndent()
    }
}

/**
 * One KPI measurement. [onSuccess] (the ADR-0237 liveness heartbeat) runs only after the gauges
 * were updated, so a measurement that throws leaves the heartbeat ageing and the fleet
 * WorkflowLivenessStale fires instead of the gauges silently freezing at their last value.
 */
class LegalKpiRun(
    private val query: LegalKpiQuery,
    private val metrics: LegalKpiMetrics,
    private val onSuccess: () -> Unit,
) {
    fun run() {
        metrics.record(query.read())
        onSuccess()
    }
}

/**
 * Measures at boot (`@Startup`, so a broken query stops the pod instead of leaving the KPI
 * alerts blind) and every 5 minutes. Plain blocking method: this service is JDBC, not reactive.
 * Heartbeat `workflow="legal-kpi-measure"` (seeded at registration by DomainMetrics, never EPOCH).
 */
@Startup
@ApplicationScoped
internal class LegalKpiScheduler(
    dataSource: DataSource,
    registry: Instance<MeterRegistry>,
    domainMetrics: DomainMetrics,
) {
    private val liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW, INTERVAL)
    private val kpis = LegalKpiRun(
        LegalKpiQuery(dataSource),
        LegalKpiMetrics(if (registry.isResolvable) registry.get() else null),
    ) { liveness.recordSuccess() }

    init {
        measure()
    }

    @Scheduled(every = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun measure() = kpis.run()

    private companion object {
        const val WORKFLOW = "legal-kpi-measure"
        val INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
