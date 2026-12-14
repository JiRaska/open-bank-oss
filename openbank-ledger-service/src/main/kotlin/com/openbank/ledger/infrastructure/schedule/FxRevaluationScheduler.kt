// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.schedule

import com.openbank.ledger.application.port.`in`.FxRevaluationRun
import com.openbank.ledger.application.port.`in`.FxRevaluationUseCase
import com.openbank.ledger.application.port.`in`.RevalueFxCommand
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/**
 * Daily job that marks foreign FX positions to the ČNB fixing (ADR-0046) at 15:00 Europe/Prague —
 * after fx-service has ingested the day's fixing (~14:40). The revaluation is idempotent per
 * business day and fixing. The journal and revaluation event share the transaction. Cluster locking
 * keeps concurrent rollout pods from revaluing together; the losing pod records no outcome.
 * The manual revaluation endpoint remains available for backfill.
 */
@ApplicationScoped
class FxRevaluationScheduler(
    private val useCase: FxRevaluationUseCase,
    private val clusterLock: ClusterLock,
    private val domainMetrics: DomainMetrics,
) {
    private val log: Logger = Logger.getLogger(FxRevaluationScheduler::class.java)
    private val zone: ZoneId = ZoneId.of("Europe/Prague")

    // Nullable, not `lateinit`: the gauge is a diagnostic, and a money-path job must never fail
    // because its observability wiring was not initialised. `lateinit` turns a missed StartupEvent
    // into an UninitializedPropertyAccessException thrown from the middle of the run.
    private var liveness: WorkflowLivenessRecorder? = null

    // ADR-0160 mechanism 3. Registered once at startup (CDI beans are singletons), not per-run —
    // matches DomainMetrics.registerOutboxBacklog's "call once" contract and the one pre-existing
    // adopter, StandingOrderExecutionScheduler. Before this, a revaluation that stopped that stopped
    // running left NO runtime signal at all: this job has no metric, no watchdog and no alert rule of any
    // kind, so success and failure both ended in a log line (#2239).
    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") ev: StartupEvent) {
        // A switched-off job registers no heartbeat (ScheduleSwitch): it cannot run, so a seeded
        // age would only grow until WorkflowLivenessStale fired on an instance that runs without it.
        if (!ScheduleSwitch.isOff(CRON_PROPERTY)) {
            liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofDays(1))
        }
    }

    // `suspend`, never `runBlocking` (#2187, the fleet sweep of #2148). Quarkus invokes a plain
    // @Scheduled method on a bare `executor-thread`, which carries no Vert.x context, so
    // `runBlocking { clusterLock.tryRunExclusively(…) }` ran [PostgresClusterLock]'s
    // `Panache.withTransaction` off the event loop and threw
    // `HR000068: This method should exclusively be invoked from a Vert.x EventLoop thread`.
    // No tick reached the revaluation, so no FX position was marked to the fixing. A suspending @Scheduled method is
    // dispatched by Quarkus on a proper (duplicated) Vert.x context instead.
    //
    // The cron is a config expression (same default as before) purely so an IT can shrink it and
    // drive the *real* scheduler dispatch — calling this method directly supplies a context the
    // scheduler does not, and would pass against the broken code.
    @Scheduled(
        cron = "{openbank.ledger.fx-revaluation.cron:0 0 15 * * ?}",
        timeZone = "Europe/Prague",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun revalueDaily() {
        @Suppress("TooGenericExceptionCaught")
        val run = try {
            clusterLock.tryRunExclusively(JOB_NAME, ::attemptRevaluation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        if (run == null) {
            log.infof("Daily FX revaluation: another pod already holds this tick's lock — skipping")
            return
        }
        // Journal and outbox changes count only after the lock transaction returns.
        run.fold(
            onSuccess = ::recordOutcome,
            onFailure = { failure ->
                liveness?.recordRun(WorkflowOutcome.Failed)
                log.errorf(failure, "Daily FX revaluation failed: %s", failure.message)
            },
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun attemptRevaluation(): Result<FxRevaluationRun> = try {
        Result.success(useCase.revalueWithOutcome(RevalueFxCommand(LocalDate.now(zone))))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private fun recordOutcome(run: FxRevaluationRun) {
        val result = run.result
        when {
            run.newlyPosted -> log.infof("Daily FX revaluation posted for %s: %s", result.date, result.movements)
            result.posted -> log.infof("Daily FX revaluation for %s: journal already posted", result.date)
            else -> log.infof("Daily FX revaluation for %s: no movement posted", result.date)
        }
        liveness?.recordRun(
            succeeded = if (run.newlyPosted) 1 else 0,
            failedByReason = mapOf("missing_fixing" to run.missingFixings),
        )
    }

    internal companion object {
        const val JOB_NAME = "ledger.fx-revaluation"

        /** ADR-0160 mechanism 3 workflow tag — stable, low-cardinality. */
        const val WORKFLOW_NAME = "ledger-fx-revaluation"

        /** The property this job's `@Scheduled` cron expression reads. */
        const val CRON_PROPERTY = "openbank.ledger.fx-revaluation.cron"
    }
}
