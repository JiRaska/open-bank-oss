// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.scheduling

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.psd2.infrastructure.persistence.PgFundsCheckLedger
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import java.time.Duration

/**
 * Deletes the refused amounts and counts of consents whose 24 hours are over. Two pods deleting at once do no
 * harm. Must stay a `suspend fun`: a plain one carries no Vert.x context.
 */
@ApplicationScoped
class FundsCheckPurge(private val checks: PgFundsCheckLedger, private val metrics: DomainMetrics) {
    private var liveness: WorkflowLivenessRecorder? = null

    /** At the start, because this bean is lazy and a heartbeat registered later would be missing until then. */
    fun register(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = metrics.registerWorkflowLiveness(WORKFLOW, EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "{openbank.psd2.funds-confirmation.purge-every}",
        identity = "psd2-funds-check-purge",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun purge() {
        checks.purge()
        liveness?.recordSuccess()
    }

    private companion object {
        const val WORKFLOW = "psd2-funds-check-purge"

        /** The default of `openbank.psd2.funds-confirmation.purge-every`. */
        val EXPECTED_INTERVAL: Duration = Duration.ofHours(1)
    }
}
