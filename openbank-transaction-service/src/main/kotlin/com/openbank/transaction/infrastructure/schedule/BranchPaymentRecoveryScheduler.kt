// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.transaction.infrastructure.schedule

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.transaction.application.workflow.BranchPaymentDispatch
import com.openbank.transaction.infrastructure.persistence.repository.PendingBranchPayments
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Recovers the commit-before-Temporal-start gap; the workflow id is the durable dispatch key. */
@ApplicationScoped
class BranchPaymentRecoveryScheduler(
    private val transactions: PendingBranchPayments,
    private val dispatch: BranchPaymentDispatch,
    private val clock: Clock,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.transaction.branch-recovery.interval", defaultValue = "PT10S")
    private val interval: Duration,
    @ConfigProperty(name = "openbank.transaction.branch-recovery.enabled", defaultValue = "true")
    private val enabled: Boolean,
) {
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        if (enabled) liveness = metrics.registerWorkflowLiveness("branch-payment-recovery", interval)
    }

    // Failures still escape to the scheduler so remaining payments can be retried.
    @Suppress("TooGenericExceptionCaught")
    @Scheduled(
        every = "${'$'}{openbank.transaction.branch-recovery.interval:PT10S}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun recover() {
        if (!enabled) return
        val cutoff = clock.instant().minusSeconds(DISPATCH_GRACE_SECONDS)
        var started = 0
        try {
            startPending(cutoff) { started++ }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(succeeded = started, failedByReason = mapOf("recovery_failed" to 1))
            throw failure
        }
        liveness?.recordRun(succeeded = started)
    }

    private suspend fun startPending(cutoff: Instant, onStarted: () -> Unit) {
        var pending = transactions.findPending(cutoff, null)
        while (pending.isNotEmpty()) {
            for (id in pending) {
                if (dispatch.startIfAbsent(id)) onStarted()
            }
            pending = transactions.findPending(cutoff, pending.last())
        }
    }

    private companion object {
        const val DISPATCH_GRACE_SECONDS = 60L
    }
}
