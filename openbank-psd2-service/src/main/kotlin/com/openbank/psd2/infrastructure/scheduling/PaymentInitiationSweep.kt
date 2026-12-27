// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.scheduling

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.psd2.application.port.`in`.PaymentInitiationUseCase
import com.openbank.psd2.application.port.out.PaymentInitiationStore
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Sends payments the PSU has approved even when the third party never asks for their status, and closes
 * those whose approval ran out. Must stay a `suspend fun`: a plain one carries no Vert.x context.
 */
@ApplicationScoped
class PaymentInitiationSweep(
    private val payments: PaymentInitiationUseCase,
    private val store: PaymentInitiationStore,
    private val metrics: DomainMetrics,
) {
    private val log = Logger.getLogger(PaymentInitiationSweep::class.java)

    private var liveness: WorkflowLivenessRecorder? = null

    /** At the start, because this bean is lazy and a heartbeat registered later would be missing until then. */
    fun register(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = metrics.registerWorkflowLiveness(WORKFLOW, EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "{openbank.psd2.payment-sweep.every}",
        identity = "psd2-payment-initiation-sweep",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    @Suppress("TooGenericExceptionCaught") // one payment that cannot advance must not hold up the others
    suspend fun sweep() {
        store.unfinished(BATCH).forEach { id ->
            try {
                payments.advance(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warnf(e, "Payment initiation %s could not advance; it will be tried again", id)
            }
        }
        liveness?.recordSuccess()
    }

    private companion object {
        const val BATCH = 50
        const val WORKFLOW = "psd2-payment-initiation-sweep"

        /** The default of `openbank.psd2.payment-sweep.every`. */
        val EXPECTED_INTERVAL: Duration = Duration.ofSeconds(30)
    }
}
