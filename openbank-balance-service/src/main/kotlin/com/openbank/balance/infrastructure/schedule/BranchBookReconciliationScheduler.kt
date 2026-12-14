// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.infrastructure.persistence.repository.BranchBookReconciliations
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.lock.ClusterLock
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.LocalDate

/** Reader-first: the projection cutover enables periodic retry, including after a restart. */
@ApplicationScoped
class BranchBookReconciliationScheduler(
    private val reports: BranchBookReconciliations,
    private val clock: Clock,
    private val lock: ClusterLock,
    @ConfigProperty(name = "openbank.balance.projection.enabled", defaultValue = "false")
    private val enabled: Boolean,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.balance.branch-reconciliation.interval", defaultValue = "PT1M")
    private val interval: Duration,
) {
    private var liveness: WorkflowLivenessRecorder? = null

    fun onStart(@Observes @Suppress("UnusedParameter") event: StartupEvent) {
        if (enabled) {
            liveness = metrics.registerWorkflowLiveness("branch-book-reconciliation", interval)
        }
    }

    // The scheduler boundary records an escaping failure before rethrowing it.
    @Suppress("TooGenericExceptionCaught")
    @Scheduled(
        every = "{openbank.balance.branch-reconciliation.interval:PT1M}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun reconcile() {
        if (!enabled) return
        var completed = 0
        var reporting = false
        val acquired = try {
            lock.tryRunExclusively("balance.branch-book-reconciliation") {
                reporting = true
                for (bank in reports.banks()) {
                    reports.run(bank, LocalDate.now(clock))
                    completed++
                }
                reporting = false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Report writes use their own pool connection. Completed writes survive a later failure.
            val reason = if (reporting) "report_failed" else "lock_failed"
            liveness?.recordRun(succeeded = completed, failedByReason = mapOf(reason to 1))
            throw failure
        }
        // Count a clean run only after the lock transaction is complete.
        if (acquired != null) liveness?.recordRun(succeeded = completed)
    }
}
