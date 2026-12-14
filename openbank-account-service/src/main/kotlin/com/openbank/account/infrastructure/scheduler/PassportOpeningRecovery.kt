// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.port.out.PassportCommitment
import com.openbank.account.application.port.out.PassportOpeningJob
import com.openbank.account.application.usecase.AccountService
import com.openbank.account.application.usecase.PassportOpeningRecoveryResult
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowOutcome
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

@Startup
@ApplicationScoped
class PassportOpeningRecovery(
    private val passport: PassportCommitment,
    private val accounts: AccountService,
    metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.account.passport-recovery.interval", defaultValue = "10s")
    interval: Duration,
) {
    private val liveness = metrics.registerWorkflowLiveness("account-passport-opening-recovery", interval)

    @Suppress("TooGenericExceptionCaught") // Record a failed claim before propagating it.
    @Scheduled(
        every = "{openbank.account.passport-recovery.interval:10s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "passport-opening-recovery",
    )
    suspend fun recoverDueOpenings() {
        val jobs = try {
            passport.claimOpenings(BATCH_SIZE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        var committed = 0
        var held = 0
        var failed = 0
        for (job in jobs) {
            when (recover(job)) {
                PassportOpeningRecoveryResult.COMMITTED -> committed++
                PassportOpeningRecoveryResult.ALREADY_COMMITTED -> Unit
                PassportOpeningRecoveryResult.HELD -> held++
                null -> failed++
            }
        }
        liveness.recordRun(
            succeeded = committed,
            failedByReason = mapOf("recovery_held" to held, "recovery" to failed),
        )
    }

    @Suppress("TooGenericExceptionCaught") // The lease expires so a failed job can be retried.
    private suspend fun recover(job: PassportOpeningJob): PassportOpeningRecoveryResult? = try {
        accounts.recoverPassportOpening(job)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Avoid logging request/response content.
        LOG.warnf("Passport opening recovery will retry (%s)", failure.javaClass.simpleName)
        null
    }

    private companion object {
        const val BATCH_SIZE = 8
        val LOG: Logger = Logger.getLogger(PassportOpeningRecovery::class.java)
    }
}
