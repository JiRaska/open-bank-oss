// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.swift.application.usecase.SwiftScreeningCases
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration

/**
 * Opens the compliance cases that could not be opened when screening stopped the message, and asks again for
 * the case of a hold that aml-service has not reported (#15724). Two
 * replicas may try the same case; its idempotency key lets aml-service open it once.
 */
@ApplicationScoped
class SwiftScreeningCaseScheduler(
    private val cases: SwiftScreeningCases,
    private val domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.swift.screening-case-retry.enabled", defaultValue = "true")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.swift.screening-case-retry.batch-size", defaultValue = "20")
    private val batchSize: Int,
) {
    private var liveness: WorkflowLivenessRecorder? = null

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (enabled) {
            liveness = domainMetrics.registerWorkflowLiveness(
                "swift-screening-case-retry",
                Duration.ofSeconds(INTERVAL_SECONDS),
            )
        }
    }

    @Scheduled(
        every = "\${openbank.swift.screening-case-retry.every:60s}",
        delayed = "\${openbank.swift.screening-case-retry.delayed:45s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        if (!enabled) return
        cases.openPending(batchSize)
        liveness?.recordSuccess()
    }

    private companion object {
        const val INTERVAL_SECONDS = 60L
    }
}
