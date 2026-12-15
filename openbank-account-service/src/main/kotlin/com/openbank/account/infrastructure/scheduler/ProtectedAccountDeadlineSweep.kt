// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.usecase.ProtectedAccountRedesignationService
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
import java.util.UUID

/**
 * Escalates protected-account requests past their §304c(1) deadline (held for a missing court
 * notice, or ready but not established), and open §304c(4) re-designations past theirs. A `suspend fun` for the same reason as
 * [SavingsProposalExpiryScheduler]: a plain `@Scheduled` method has no Vert.x context.
 */
@ApplicationScoped
class ProtectedAccountDeadlineSweep(
    private val service: ProtectedAccountService,
    private val redesignations: ProtectedAccountRedesignationService,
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
        val establishment = escalateAll("establishment", { excluded -> service.overdueIds(excluded = excluded) }) {
            service.escalateIfOverdue(it)
        }
        val redesignation = escalateAll(
            "re-designation",
            { excluded -> redesignations.overdueIds(excluded = excluded) },
        ) {
            redesignations.escalateIfOverdue(it)
        }
        // The heartbeat records success only when both lists loaded and every item succeeded.
        if (establishment && redesignation) liveness?.recordSuccess()
    }

    /**
     * One bad row must not stop the rest: each request is its own transaction, failures are
     * counted and logged. Failed ids are excluded only from subsequent pages of this run, so a full
     * page of permanently broken oldest rows cannot starve newer deadlines. Returns whether every
     * list loaded and every item succeeded.
     */
    private suspend fun escalateAll(
        kind: String,
        list: suspend (Set<UUID>) -> List<UUID>,
        escalate: suspend (UUID) -> Boolean,
    ): Boolean {
        val excluded = mutableSetOf<UUID>()
        var escalated = 0
        var failed = 0
        while (true) {
            val ids = runCatching { list(excluded) }
                .onFailure { log.errorf(it, "protected-account %s sweep could not list overdue requests", kind) }
                .getOrNull() ?: return false
            if (ids.isEmpty()) break
            for (id in ids) {
                runCatching { escalate(id) }
                    .onSuccess { if (it) escalated++ }
                    .onFailure {
                        failed++
                        excluded += id
                        registry.counter(FAILURE_METRIC, "kind", kind).increment()
                        log.errorf(it, "protected-account %s escalation failed for request %s", kind, id)
                    }
            }
        }
        if (escalated > 0) log.warnf("escalated %d overdue protected-account %s(s)", escalated, kind)
        return failed == 0
    }

    private companion object {
        const val WORKFLOW_NAME = "account-protected-account-deadline"
        const val FAILURE_METRIC = "openbank.protected_account.escalation.failures"
        const val EXPECTED_INTERVAL_MINUTES = 30L
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(EXPECTED_INTERVAL_MINUTES)
    }
}
