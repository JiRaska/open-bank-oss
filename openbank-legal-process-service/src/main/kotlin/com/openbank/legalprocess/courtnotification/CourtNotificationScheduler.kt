// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import com.openbank.libs.observability.DomainMetrics
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Escalation sweep and SLA measurement for court-notification obligations. `@Startup` so the first
 * SLA reading comes from the database at boot. Plain blocking methods: JDBC only, no Vert.x
 * context needed (see the note on ReplyScheduler).
 */
@Startup
@ApplicationScoped
internal class CourtNotificationScheduler(
    private val store: PostgresCourtNotifications,
    private val metrics: CourtNotificationMetrics,
    domainMetrics: DomainMetrics,
) {
    private val log = Logger.getLogger(CourtNotificationScheduler::class.java)
    private val liveness = domainMetrics.registerWorkflowLiveness("legal-court-notification-sweep", INTERVAL)

    init {
        metrics.measured(store.measure())
    }

    @Scheduled(every = "15m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun sweep() {
        val rematched = store.rematch()
        if (rematched > 0) log.infof("re-matched %d court notification placeholders to attested courts", rematched)
        val escalated = store.escalateOverdue()
        if (escalated > 0) {
            metrics.escalated(escalated)
            log.warnf("escalated %d overdue court notification obligations", escalated)
        }
        metrics.measured(store.measure())
        liveness.recordSuccess()
    }

    private companion object {
        val INTERVAL: Duration = Duration.ofMinutes(15)
    }
}
