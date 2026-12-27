// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.observability

import com.openbank.dispute.application.port.out.RefundDeadlineRepository
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * `openbank_disputes_refund_overdue`: unauthorised payments whose refund day is over and whose
 * customer has no money back, wherever the refund got stuck: undecided, unapproved, requested but
 * not booked, or refused (Directive 2015/2366 Art. 73, #15759). It reads the dispute, not the
 * booking service, so it also counts while the automatic refund is switched off.
 * `openbank_disputes_refund_due_today`: the same refunds on their last day, while there is still time.
 *
 * It reports 0 until the first refresh, so a restart can delay an alert but not raise one.
 */
@Startup
@ApplicationScoped
class RefundDeadlineGauge(
    private val deadlines: RefundDeadlineRepository,
    private val registry: MeterRegistry,
    private val metrics: DomainMetrics,
) {
    private val overdue = AtomicLong(0)
    private val dueToday = AtomicLong(0)
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        val every = Duration.ofSeconds(REFRESH_SECONDS)
        liveness = metrics.registerWorkflowLiveness("refund-deadline-gauge-refresh", every)
        gauge("openbank.disputes.refund_overdue", overdue)
        gauge("openbank.disputes.refund_due_today", dueToday)
    }

    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        // First, so a claim from before refunds existed is counted too.
        deadlines.startMissing(BATCH).awaitSuspending()
        val today = LocalDate.now(Clock.system(BANK_TIME))
        overdue.set(deadlines.countOverdue(today).awaitSuspending())
        dueToday.set(deadlines.countDueOn(today).awaitSuspending())
        liveness?.recordSuccess()
    }

    private fun gauge(name: String, value: AtomicLong) {
        Gauge.builder(name, value) { it.get().toDouble() }
            .tag("service", "dispute")
            .strongReference(true)
            .register(registry)
    }

    private companion object {
        const val BATCH = 500
        const val REFRESH_SECONDS = 30L
        val BANK_TIME: ZoneId = ZoneId.of("Europe/Prague")
    }
}
