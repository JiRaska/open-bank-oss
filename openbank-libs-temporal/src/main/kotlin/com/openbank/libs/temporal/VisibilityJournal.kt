// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.temporal

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionMetadata
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Read visibility independently of workflow execution. Never log workflow IDs, memo, payloads or exceptions. */
internal class VisibilityJournal {
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "workflow-visibility").apply { isDaemon = true }
    }
    private var since = Instant.now().minusSeconds(HISTORY_SECONDS)
    private var refreshRunning = Instant.now()
    private var recent = emptySet<String>()

    fun start(client: WorkflowClient, queue: String) {
        if (!QUEUE.matches(queue)) return
        worker.scheduleWithFixedDelay(
            { collect(client, queue) },
            POLL_SECONDS,
            POLL_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    fun close() {
        worker.shutdownNow()
    }

    private fun collect(client: WorkflowClient, queue: String) {
        val until = Instant.now()
        val includeRunning = until >= refreshRunning
        val running = if (includeRunning) " OR ExecutionStatus = 'Running'" else ""
        val filter = "TaskQueue = '$queue' AND (StartTime >= '$since' OR CloseTime >= '$since'$running)"
        try {
            recent = publish(client, filter, queue, until.minusSeconds(OVERLAP_SECONDS))
            if (includeRunning) refreshRunning = until.plusSeconds(REFRESH_SECONDS)
            since = until.minusSeconds(OVERLAP_SECONDS)
        } catch (_: RuntimeException) {
            LOG.warning("Temporal visibility journal unavailable")
        }
    }

    internal fun publish(client: WorkflowClient, filter: String, queue: String, cutoff: Instant): Set<String> {
        val overlap = mutableSetOf<String>()
        client.listExecutions(filter).use { stream ->
            stream.forEach { row ->
                if (row.taskQueue != queue) return@forEach
                val line = record(row) ?: return@forEach
                if (line !in recent) LOG.info(line)
                if ((row.closeTime ?: row.startTime) >= cutoff) overlap.add(line)
            }
        }
        return overlap
    }

    internal companion object {
        private const val REFRESH_SECONDS = 3600L
        private const val HISTORY_SECONDS = 86400L
        private const val OVERLAP_SECONDS = 120L
        private const val POLL_SECONDS = 60L
        private val LOG = Logger.getLogger(VisibilityJournal::class.java.name)
        private val QUEUE = Regex("[A-Za-z0-9._-]+")
        private val TYPE = Regex("[A-Za-z][A-Za-z0-9_]*")
        private val RUN = Regex("[a-f0-9-]{36}")

        fun record(row: WorkflowExecutionMetadata): String? {
            val type = row.workflowType
            val id = row.execution.runId
            if (!TYPE.matches(type) || !RUN.matches(id)) return null
            val parent = row.parentExecution?.runId?.takeIf(RUN::matches) ?: "-"
            val status = row.status.name.removePrefix("WORKFLOW_EXECUTION_STATUS_")
            val start = row.startTime.toEpochMilli()
            val end = row.closeTime?.toEpochMilli() ?: 0L
            return "OBRUN1 T - $type $id $parent $status 0 $start $end 0 END"
        }
    }
}
