// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore
import com.openbank.libs.observability.DomainMetrics
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

/**
 * #16650: MCP connection activity is kept 90 days (ADR-0118 session-log tier). `suspend fun`, the
 * fleet convention: a plain `@Scheduled` method has no Vert.x context for the reactive pool
 * (`rules.yaml: scheduled_methods`). Drains in bounded chunks so a backlog never holds one long
 * DELETE; the next tick continues.
 */
@Startup
@ApplicationScoped
class McpConnectionActivityRetentionJob(
    private val activity: McpConnectionActivityStore,
    domainMetrics: DomainMetrics,
) {
    private val liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofMinutes(INTERVAL_MINUTES))

    @Suppress("TooGenericExceptionCaught") // Record committed batches before propagating a failed purge.
    @Scheduled(
        every = "\${openbank.delegation.mcp-activity-retention.every:15m}",
        identity = WORKFLOW_NAME,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun purge() {
        var deleted = 0
        try {
            var rounds = 0
            while (rounds < MAX_ROUNDS) {
                val batch = activity.purgeExpired(CHUNK)
                deleted += batch
                if (batch != CHUNK) break
                rounds++
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness.recordRun(succeeded = deleted, failedByReason = mapOf("purge_failed" to 1))
            throw failure
        }
        liveness.recordRun(succeeded = deleted)
    }

    private companion object {
        const val INTERVAL_MINUTES = 15L
        const val CHUNK = 5_000
        const val MAX_ROUNDS = 20
        const val WORKFLOW_NAME = "mcp-connection-activity-retention"
    }
}
