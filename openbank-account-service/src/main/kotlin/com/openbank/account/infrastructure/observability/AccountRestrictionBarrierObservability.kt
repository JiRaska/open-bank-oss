// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.observability

import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/** Current durable fail-closed state: 1 = restricted standing is UNKNOWN, 0 = no barrier, -1 = unknown evidence. */
@Startup
@ApplicationScoped
class AccountRestrictionBarrierObservability(
    private val failures: AccountRestrictionFailureStore,
    private val registry: MeterRegistry,
    private val domainMetrics: DomainMetrics,
) {
    private val log = Logger.getLogger(AccountRestrictionBarrierObservability::class.java)
    private val active = AtomicLong(NOT_MEASURED)
    private lateinit var liveness: WorkflowLivenessRecorder

    @PostConstruct
    fun register() {
        Gauge.builder(BARRIER_METRIC, active) { it.get().toDouble() }
            .description("Durable account-restriction failure barrier: 1 active, 0 absent, -1 not measured")
            .tag("service", "account")
            .register(registry)
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "{openbank.account.restriction.barrier-refresh:1m}",
        delayed = "15s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "account-restriction-barrier-gauge",
    )
    @Suppress("TooGenericExceptionCaught")
    suspend fun refresh() {
        try {
            active.set(if (failures.hasFailures()) 1 else 0)
            liveness.recordRun(WorkflowOutcome.Succeeded(1))
        } catch (cancelled: CancellationException) {
            active.set(NOT_MEASURED)
            throw cancelled
        } catch (failure: Exception) {
            // A stale zero must never masquerade as proof that the durable barrier is empty.
            active.set(NOT_MEASURED)
            liveness.recordRun(WorkflowOutcome.Failed)
            log.warnf("restriction-barrier read failed; gauge is -1: %s", failure.toString())
        }
    }

    fun current(): Long = active.get()

    companion object {
        const val BARRIER_METRIC = "openbank.account.restriction.source_failure_active"
        const val WORKFLOW_NAME = "account-restriction-barrier-gauge"
        const val NOT_MEASURED = -1L
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(1)
    }
}
