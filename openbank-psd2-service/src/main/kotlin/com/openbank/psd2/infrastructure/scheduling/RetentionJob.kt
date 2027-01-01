// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.scheduling

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.psd2.application.usecase.RetentionSettings
import com.openbank.psd2.infrastructure.persistence.PgRetention
import com.openbank.psd2.infrastructure.persistence.RetainedRecord
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Deletes payment orders, account accesses and approval requests after their retention period (ADR-0118,
 * #15016). Off by default; switched on it only counts, until [RetentionSettings] says to delete.
 *
 * Must stay a `suspend fun`: a plain one carries no Vert.x context. The heartbeat exists only where the job
 * deletes, because a heartbeat of a job that only counts would claim a retention nobody enforces.
 */
@ApplicationScoped
class RetentionJob(
    private val records: PgRetention,
    private val settings: RetentionSettings,
    private val metrics: DomainMetrics,
    private val registry: MeterRegistry,
) {
    private val log = Logger.getLogger(RetentionJob::class.java)
    private val dueNow = ConcurrentHashMap<RetainedRecord, Long>()
    private val unfinishedNow = ConcurrentHashMap<RetainedRecord, Long>()
    private var liveness: WorkflowLivenessRecorder? = null

    /** At the start, because this bean is lazy: a wrong period stops the start, and no series appears late. */
    fun register(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        log.infof("Retention: counts=%s, deletes=%s, years=%d", settings.counts, settings.deletes, settings.years)
        if (!settings.counts) return
        RetainedRecord.entries.forEach { record ->
            gauge("openbank.psd2.retention.due", record, ::due)
            gauge("openbank.psd2.retention.unfinished", record, ::unfinished)
            deleted(record)
        }
        if (settings.deletes) liveness = metrics.registerWorkflowLiveness(WORKFLOW, EXPECTED_INTERVAL)
    }

    /** Records past their period that a deletion would remove, as of the last run; null before it or after a failure. */
    fun due(record: RetainedRecord): Long? = dueNow[record]

    /** Records past their period that stay because they are not final, likewise. */
    fun unfinished(record: RetainedRecord): Long? = unfinishedNow[record]

    @Scheduled(
        cron = "{openbank.retention.psd2.cron}",
        identity = WORKFLOW,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun enforce() {
        if (!settings.counts) return
        // A plain loop: one table that fails must not keep the others from their turn.
        val failed = RetainedRecord.entries.filterNot { handled(it) }
        if (failed.isEmpty()) liveness?.recordSuccess()
    }

    @Suppress("TooGenericExceptionCaught") // whatever fails for one table, the others still get their turn
    private suspend fun handled(record: RetainedRecord): Boolean = try {
        val removed = if (settings.deletes) deleteDue(record) else 0
        val due = records.due(record, settings.years)
        val unfinished = records.unfinished(record, settings.years)
        dueNow[record] = due
        unfinishedNow[record] = unfinished
        log.infof(
            "Retention of %s: %d deleted, %d past the period, %d past it but not final",
            record.table,
            removed,
            due,
            unfinished,
        )
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The old numbers would read as a fresh count.
        dueNow.remove(record)
        unfinishedNow.remove(record)
        log.errorf(e, "Retention of %s failed; the next run tries again", record.table)
        false
    }

    private suspend fun deleteDue(record: RetainedRecord): Int {
        var total = 0
        for (batch in 1..settings.maxBatches) {
            val removed = records.delete(record, settings.years, settings.batchSize)
            total += removed
            deleted(record).increment(removed.toDouble())
            if (removed < settings.batchSize) break
        }
        return total
    }

    private fun deleted(record: RetainedRecord): Counter =
        Counter.builder("openbank.psd2.retention.deleted").tag("table", record.table).register(registry)

    /** Gauges show no number while there is none: 0 would say that nothing is due. */
    private fun gauge(name: String, record: RetainedRecord, count: (RetainedRecord) -> Long?) {
        Gauge.builder(name) { count(record)?.toDouble() ?: Double.NaN }.tag("table", record.table).register(registry)
    }

    private companion object {
        const val WORKFLOW = "psd2-retention"

        /** The default of `openbank.retention.psd2.cron` is once a day. */
        val EXPECTED_INTERVAL: Duration = Duration.ofDays(1)
    }
}
