// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.settlement.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.settlement.application.port.out.SettlementOutboxRepository
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/** Includes DEAD and stale DISPATCHING rows, so exhausting retries cannot clear the alert. */
@Startup
@ApplicationScoped
class SettlementAuditBacklogGauge(
    private val repository: SettlementOutboxRepository,
    registry: MeterRegistry,
    private val clock: Clock,
    metrics: DomainMetrics,
) {
    private val age = AtomicLong()
    private val liveness = metrics.registerWorkflowLiveness(
        "settlement-audit-backlog",
        Duration.ofSeconds(REFRESH_SECONDS),
    )

    init {
        Gauge.builder(METRIC, age) { it.get().toDouble() }.tag("service", "settlement")
            .strongReference(true).register(registry)
    }

    @Suppress("TooGenericExceptionCaught") // Record a failed refresh before rethrowing it.
    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        val refreshedAge = try {
            val oldest = repository.oldestUnsentAt()
            oldest?.let { maxOf(0, Duration.between(it, clock.instant()).seconds) } ?: 0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        age.set(refreshedAge)
        // A known-empty backlog still produces one age observation.
        liveness.recordRun(succeeded = 1)
    }

    companion object {
        private const val REFRESH_SECONDS = 30L
        const val METRIC = "openbank.settlement.audit.unsent.oldest.age.seconds"
    }
}
