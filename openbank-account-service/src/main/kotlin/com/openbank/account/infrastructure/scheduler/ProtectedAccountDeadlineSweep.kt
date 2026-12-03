// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.usecase.ProtectedAccountService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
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
        val escalated = runCatching { service.escalateOverdue() }
            .onSuccess { liveness?.recordSuccess() }
            .onFailure { log.error("protected-account deadline sweep failed", it) }
            .getOrDefault(0)
        if (escalated > 0) log.warnf("escalated %d overdue protected-account request(s)", escalated)
    }

    private companion object {
        const val WORKFLOW_NAME = "account-protected-account-deadline"
        const val EXPECTED_INTERVAL_MINUTES = 30L
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(EXPECTED_INTERVAL_MINUTES)
    }
}
