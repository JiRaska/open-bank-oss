// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.party.application.usecase.PartyErasureService
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration

/** Measures erasures that a service has not answered (#15755). Reads only; it repairs nothing. */
@ApplicationScoped
class PartyErasureMonitor(
    private val erasures: PartyErasureService,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.party.erasure.answer-within", defaultValue = "PT24H")
    private val answerWithin: Duration,
) {
    private lateinit var liveness: WorkflowLivenessRecorder

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = metrics.registerWorkflowLiveness("party-erasure-monitor", EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "{openbank.party.erasure.monitor-every}",
        delayed = "{openbank.party.erasure.monitor-initial-delay}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "party-erasure-monitor",
    )
    suspend fun tick() {
        erasures.measure(answerWithin)
        liveness.recordSuccess()
    }

    private companion object {
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(15)
    }
}
