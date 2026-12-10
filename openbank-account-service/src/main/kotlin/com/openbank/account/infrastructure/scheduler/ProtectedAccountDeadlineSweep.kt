// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.usecase.ProtectedAccountService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Escalates protected-account requests past their §304c(1) deadline (held for a missing court
 * notice, or ready but not established). A `suspend fun` for the same reason as
 * [SavingsProposalExpiryScheduler]: a plain `@Scheduled` method has no Vert.x context.
 */
@ApplicationScoped
class ProtectedAccountDeadlineSweep(
    private val service: ProtectedAccountService,
    private val domainMetrics: DomainMetrics,
    private val registry: MeterRegistry,
) {
    private val log: Logger = Logger.getLogger(ProtectedAccountDeadlineSweep::class.java)

    private var liveness: WorkflowLivenessRecorder? = null

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        cron = "\${openbank.protected-account.deadline-sweep-cron:0 */30 * * * ?}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "protected-account-deadline-sweep",
    )
    suspend fun sweep() {
        val ids = runCatching { service.overdueIds() }
            .onFailure { log.error("protected-account deadline sweep could not list overdue requests", it) }
            .getOrNull() ?: return
        var escalated = 0
        var failed = 0
        // One bad row must not stop the rest: each request is its own transaction, failures are
        // counted and logged, and the heartbeat records success only when every item succeeded.
        for (id in ids) {
            runCatching { service.escalateIfOverdue(id) }
                .onSuccess { if (it) escalated++ }
                .onFailure {
                    failed++
                    registry.counter(FAILURE_METRIC).increment()
                    log.errorf(it, "protected-account deadline escalation failed for request %s", id)
                }
        }
        if (escalated > 0) log.warnf("escalated %d overdue protected-account request(s)", escalated)
        if (failed == 0) liveness?.recordSuccess()
    }

    private companion object {
        const val WORKFLOW_NAME = "account-protected-account-deadline"
        const val FAILURE_METRIC = "openbank.protected_account.escalation.failures"
        const val EXPECTED_INTERVAL_MINUTES = 30L
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(EXPECTED_INTERVAL_MINUTES)
    }
}
