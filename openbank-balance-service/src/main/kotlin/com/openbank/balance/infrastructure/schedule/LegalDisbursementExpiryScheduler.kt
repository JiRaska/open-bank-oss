// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Settles provisional allowances once a verified pack value exists, and reports legal disbursements
 * whose permit window ended without a booking releasing their hold.
 * Fail closed: it releases nothing; an operator pair releases through the maker-checker endpoints
 * once the ledger confirms REVOKED or NONE. The overdue COUNT is a gauge (one alert,
 * `BalanceLegalPermitOverdueUnbooked`); each transaction is logged once per pod, not every tick.
 */
@ApplicationScoped
class LegalDisbursementExpiryScheduler(private val service: LegalFundsService, private val clusterLock: ClusterLock) {
    private val log = Logger.getLogger(LegalDisbursementExpiryScheduler::class.java)

    @Inject
    lateinit var domainMetrics: DomainMetrics

    @Inject
    lateinit var registry: MeterRegistry

    private var liveness: WorkflowLivenessRecorder? = null
    private val overdue = AtomicInteger(0)
    private val provisional = AtomicInteger(0)
    private val reported: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
        registry.gauge(OVERDUE_METRIC, overdue)
        registry.gauge(PROVISIONAL_METRIC, provisional)
    }

    @Scheduled(
        every = "{openbank.balance.legal.expiry-every:5m}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun expire() {
        @Suppress("TooGenericExceptionCaught")
        val result = try {
            clusterLock.tryRunExclusively(JOB_NAME, ::settleAndRead)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            log.errorf(failure, "Legal disbursement expiry failed: %s", failure.message)
            throw failure
        }
        if (result != null) publishReport(result)
    }

    private suspend fun settleAndRead() = ExpiryReport(service.settleProvisionalBatch(), service.overdueUnbooked())

    private fun publishReport(report: ExpiryReport) {
        provisional.set(report.settlements.remaining)
        overdue.set(report.overdue.size)
        reported.retainAll(report.overdue.map { it.transactionId }.toSet())
        val newlyReported = report.overdue.filter { reported.add(it.transactionId) }
        newlyReported.forEach {
            log.errorf(
                "Legal disbursement %s (%s) on account %s is past its permit window and unbooked; " +
                    "held fail-closed until an operator pair releases it",
                it.transactionId,
                it.kind,
                it.accountId,
            )
        }
        liveness?.recordRun(succeeded = report.settlements.settled + newlyReported.size)
    }

    private data class ExpiryReport(
        val settlements: LegalFundsService.ProvisionalSettlement,
        val overdue: List<Disbursement>,
    )

    companion object {
        const val JOB_NAME = "balance.legal-disbursement-expiry"
        const val WORKFLOW_NAME = "balance-legal-disbursement-expiry"
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(5)
        const val OVERDUE_METRIC = "openbank.balance.legal.permit.overdue.unbooked"

        /** Open allowances still derived without a verified pack value (alert: > 0). */
        const val PROVISIONAL_METRIC = "openbank.balance.legal.allowances.provisional"
    }
}
