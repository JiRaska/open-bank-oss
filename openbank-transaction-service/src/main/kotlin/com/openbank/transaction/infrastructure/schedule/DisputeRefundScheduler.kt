// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.schedule

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.transaction.application.usecase.DisputeRefundService
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration

/**
 * Drives stored refunds to their end. Booking new ones is behind the rollout switch, and staff get
 * them while it is off. Finishing a booked one is not, so switching off never abandons it half way.
 */
@Startup
@ApplicationScoped
class DisputeRefundScheduler(
    private val refunds: DisputeRefundService,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.transaction.dispute-refund.enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.transaction.dispute-refund.interval", defaultValue = "PT10S")
    private val interval: Duration,
    @ConfigProperty(name = "quarkus.scheduler.enabled", defaultValue = "true")
    private val scheduled: Boolean,
) {
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        // A Temporal worker pod runs no schedule; a heartbeat there would only ever read as stale.
        if (scheduled) liveness = metrics.registerWorkflowLiveness("dispute-refund", interval)
    }

    @Scheduled(
        every = "${'$'}{openbank.transaction.dispute-refund.interval:PT10S}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun run() {
        if (enabled) refunds.bookReceived() else refunds.handOverReceived()
        refunds.finishBooked()
        liveness?.recordSuccess()
    }
}
