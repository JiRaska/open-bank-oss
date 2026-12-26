// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.application.usecase.HoldNotFoundException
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
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Releases ordinary holds past `expires_at` and restores the reserved amount (#19254).
 * Legal holds and holds with no expiry stay. The release uses the same path as an explicit
 * release, so a hold already captured is left unchanged.
 */
@ApplicationScoped
class OrdinaryHoldExpiryScheduler(
    private val holds: HoldRepository,
    private val balances: BalanceUseCase,
    private val clusterLock: ClusterLock,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(OrdinaryHoldExpiryScheduler::class.java)

    @Inject
    lateinit var domainMetrics: DomainMetrics

    private var liveness: WorkflowLivenessRecorder? = null

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "{openbank.balance.hold-expiry.every:5m}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun expire() {
        val ran = clusterLock.tryRunExclusively(JOB_NAME) {
            @Suppress("TooGenericExceptionCaught")
            try {
                val due = holds.findExpiredOrdinary(
                    OffsetDateTime.now(clock),
                    LegalFundsService.LEGAL_HOLD_REASONS,
                    BATCH,
                )
                due.forEach { hold ->
                    try {
                        balances.releaseHold(ReleaseHoldCommand(hold.id))
                    } catch (missing: HoldNotFoundException) {
                        // One hold the release path cannot see must not roll the tick back.
                        log.warnf(missing, "Ordinary hold expiry skipped hold %s", hold.id)
                    }
                }
            } catch (ex: Exception) {
                log.errorf(ex, "Ordinary hold expiry failed: %s", ex.message)
                throw ex
            }
        }
        // After commit: a rolled-back run is not a success.
        if (ran != null) liveness?.recordSuccess()
    }

    companion object {
        const val JOB_NAME = "balance.ordinary-hold-expiry"
        const val WORKFLOW_NAME = "balance-ordinary-hold-expiry"
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(5)
        const val BATCH = 50
    }
}
