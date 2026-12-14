// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fx.infrastructure.schedule

import com.openbank.fx.application.port.`in`.CnbRateIngestionUseCase
import com.openbank.fx.application.port.`in`.IngestCnbFixingCommand
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.FeedFetchOutcome
import com.openbank.libs.observability.FeedFetchRecorder
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Daily job that ingests the ČNB central-bank fixing shortly after its ~14:30 Europe/Prague
 * publication (ADR-0046: 14:40). Ingestion is idempotent per business day, so a missed or repeated
 * run is harmless, which is what makes the boot-time catch-up trigger safe. Failures are logged
 * and swallowed. Coroutine cancellation propagates. The manual ingest endpoint covers backfill.
 */
@ApplicationScoped
class CnbRateIngestionScheduler(
    private val useCase: CnbRateIngestionUseCase,
    private val domainMetrics: DomainMetrics,
) {
    private val log = Logger.getLogger(CnbRateIngestionScheduler::class.java)

    // Nullable, not `lateinit`: the gauge is a diagnostic, and a money-path job must never fail
    // because its observability wiring was not initialised. `lateinit` turns a missed StartupEvent
    // into an UninitializedPropertyAccessException thrown from the middle of the run.
    private var liveness: WorkflowLivenessRecorder? = null

    // The feed signal distinguishes fresh upstream data, including already-stored rates, from
    // an empty response for our currencies or a transport or parse failure (ADR-0237 point 2).
    private var feed: FeedFetchRecorder? = null

    // ADR-0160 mechanism 3. Registered once at startup (CDI beans are singletons), not per-run —
    // matches DomainMetrics.registerOutboxBacklog's "call once" contract and the one pre-existing
    // adopter, StandingOrderExecutionScheduler. Before this, a fixing ingestion that stopped that stopped
    // running left NO runtime signal at all: this job has no metric, no watchdog and no alert rule of any
    // kind, so success and failure both ended in a log line (#2239).
    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") ev: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofDays(1))
        feed = domainMetrics.registerFeedFetch(FEED_NAME, Duration.ofDays(1))
    }

    // `suspend`, never `runBlocking` (#2187, the fleet sweep of #2148). Quarkus invokes a plain
    // @Scheduled method on a bare `executor-thread`, which carries no Vert.x context, so
    // `runBlocking { useCase.ingest(…) }` ran the first reactive Panache query inside
    // (`FxRateRepository.findBySourceAndValidFrom`, via `sf.withSession`) off the event loop and
    // threw `HR000068: This method should exclusively be invoked from a Vert.x EventLoop thread`.
    // The catch below then swallowed it into a single ERROR line, so the daily ČNB fixing was
    // never once ingested and nothing else showed it. A suspending @Scheduled method is dispatched
    // by Quarkus on a proper (duplicated) Vert.x context instead.
    //
    // The cron is a config expression (same default as before) purely so an IT can shrink it and
    // drive the *real* scheduler dispatch — calling this method directly supplies a context the
    // scheduler does not, and would pass against the broken code.
    //
    // The second trigger is a boot-time catch-up, the same shape CnbPolicyRateIngestionScheduler
    // already carries: the liveness gauge is per POD, and sandbox fx pods are replaced several
    // times a day (spot/consolidation), so a pod that started after 14:40 Prague reported
    // `openbank_workflow_success_recorded == 0` for this workflow until the next day's cron, and
    // most pods never lived that long (measured 2026-11-04: 3 of 12 fx pods in 3 days ever
    // recorded a success while the ingestion itself worked). Ingestion is idempotent per business
    // day, so the catch-up run costs one unchanged fetch.
    @Suppress("TooGenericExceptionCaught")
    @Scheduled(
        cron = "{openbank.cnb.ingestion-cron:0 40 14 * * ?}",
        timeZone = "Europe/Prague",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    @Scheduled(
        every = "{openbank.cnb.startup-every:24h}",
        delayed = "{openbank.cnb.initial-delay:30s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun ingestDailyFixing() {
        val result = try {
            useCase.ingest(IngestCnbFixingCommand(date = null))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // observed-by: feed-specific failure and the workflow failure counter. The next cron
            // re-fetches the same fixing, so a failed run does not drop work.
            feed?.record(CnbFetchOutcomes.ofFailure(failure))
            liveness?.recordRun(WorkflowOutcome.Failed)
            log.errorf(failure, "ČNB fixing ingestion failed: %s", failure.message)
            return
        }
        log.infof(
            "ČNB fixing ingested for %s (#%s): %d new, %d unchanged %s",
            result.date,
            result.sequence,
            result.ingested,
            result.skipped,
            result.currencies,
        )
        val feedOutcome = CnbFetchOutcomes.of(result)
        feed?.record(feedOutcome)
        if (feedOutcome == FeedFetchOutcome.EMPTY) {
            // The fixing contained no configured currencies. An unchanged fixing still has them.
            liveness?.recordRun(WorkflowOutcome.Failed)
        } else {
            liveness?.recordRun(succeeded = result.ingested)
        }
    }

    private companion object {
        /** ADR-0160 mechanism 3 workflow tag — stable, low-cardinality. */
        const val WORKFLOW_NAME = "fx-cnb-ingestion"

        /**
         * ADR-0237 point 2 feed name — deliberately the same string the feed is declared under in
         * `.github/scripts/check-external-feeds.py`'s `FEEDS` list, so the CI probe that falsifies
         * the URL from outside and the gauge that measures freshness from inside name the same feed.
         */
        const val FEED_NAME = "cnb-daily-fixing"
    }
}
