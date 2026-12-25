// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.party.application.usecase.TaxIdBackfill
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration

/** Drives [TaxIdBackfill] (#16898). Off by default: switching it on is a deliberate rollout step. */
@ApplicationScoped
class TaxIdBackfillScheduler(
    private val backfill: TaxIdBackfill,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.party.tax-id.backfill.enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.party.tax-id.backfill.batch-size", defaultValue = "100")
    private val batchSize: Int,
    @ConfigProperty(name = "openbank.party.tax-id.backfill.max-rows-per-run", defaultValue = "1000")
    private val maxRowsPerRun: Int,
) {
    private var liveness: WorkflowLivenessRecorder? = null

    /** Registered only when enabled: a switched-off backfill has no heartbeat to miss. */
    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (enabled) liveness = metrics.registerWorkflowLiveness("party-tax-id-backfill", EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "{openbank.party.tax-id.backfill.every}",
        delayed = "{openbank.party.tax-id.backfill.initial-delay}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "party-tax-id-backfill",
    )
    suspend fun tick() {
        if (!enabled) return
        backfill.run(batchSize, maxRowsPerRun)
        liveness?.recordSuccess()
    }

    private companion object {
        val EXPECTED_INTERVAL: Duration = Duration.ofHours(1)
    }
}
