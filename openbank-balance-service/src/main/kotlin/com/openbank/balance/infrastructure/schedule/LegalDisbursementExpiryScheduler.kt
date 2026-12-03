// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.lock.ClusterLock
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Voids legal disbursements whose ledger permit expired unbooked, releasing their hold, so a
 * permit that was never used stops consuming the debtor's protected amount (fail-closed drift).
 */
@ApplicationScoped
class LegalDisbursementExpiryScheduler(
    private val service: LegalFundsService,
    private val clusterLock: ClusterLock,
) {
    private val log = Logger.getLogger(LegalDisbursementExpiryScheduler::class.java)

    @Inject
    lateinit var domainMetrics: DomainMetrics

    private var liveness: WorkflowLivenessRecorder? = null

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(every = "{openbank.balance.legal.expiry-every:5m}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun expire() {
        clusterLock.tryRunExclusively(JOB_NAME) {
            try {
                val voided = service.expireUnbooked()
                if (voided > 0) log.infof("Voided %d legal disbursement(s) whose permit expired unbooked", voided)
                liveness?.recordSuccess()
            } catch (ex: Exception) {
                log.errorf(ex, "Legal disbursement expiry failed: %s", ex.message)
            }
        }
    }

    companion object {
        const val JOB_NAME = "balance.legal-disbursement-expiry"
        const val WORKFLOW_NAME = "balance-legal-disbursement-expiry"
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
