// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.scheduler

import com.openbank.billing.application.port.out.ProductShadowQueuePort
import com.openbank.billing.application.usecase.ProductShadowService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Drives the product-IR shadow comparator (ADR-0352 phase 3) every few minutes, off the posting path.
 * Read-only towards money: it compares and counts, it never posts, so it is ON by default — a shadow
 * that is off measures nothing and the switch evidence ADR-0352 §9 requires would never accrue.
 *
 * `suspend`, never `runBlocking`: a plain @Scheduled method runs on a bare executor thread with no
 * Vert.x context and every reactive Panache call from it fails (rules.yaml scheduled_methods).
 * Liveness (ADR-0237) is registered only when enabled, so a deployment that turns the shadow off
 * does not report a permanently stale workflow.
 */
@Startup
@ApplicationScoped
class ProductShadowScheduler(
    private val service: ProductShadowService,
    private val queue: ProductShadowQueuePort,
    private val domainMetrics: DomainMetrics,
    // No Kotlin defaults on these (rules.yaml: a defaulted @ConfigProperty constructor parameter makes Arc
    // build the bean through the synthetic constructor and never apply the config); application.yaml
    // supplies every value.
    @ConfigProperty(name = "openbank.billing.product-shadow.enabled")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.billing.product-shadow.batch-size")
    private val batchSize: Int,
    @ConfigProperty(name = "openbank.billing.product-shadow.max-batches-per-run")
    private val maxBatches: Int,
    @ConfigProperty(name = "openbank.billing.product-shadow.fact-retention")
    private val factRetention: Duration,
) {

    private var liveness: WorkflowLivenessRecorder? = null
    private val log = Logger.getLogger(ProductShadowScheduler::class.java)

    // Registered at boot (`@Startup` makes this bean eager), and only when enabled, so a deployment that
    // turns the shadow off does not report a permanently stale workflow.
    init {
        if (enabled) {
            liveness =
                domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofMinutes(EXPECTED_INTERVAL_MINUTES))
        }
    }

    @Scheduled(
        every = "{openbank.billing.product-shadow.every}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    // `: Unit` is required: Quarkus refuses a suspending @Scheduled method with any other return type
    // ("Suspending scheduled business method must return Unit"), and `= runOnce()` would infer Int.
    suspend fun tick() {
        runOnce()
    }

    /**
     * One run: bounds fact retention, then drains up to [maxBatches] batches. Split from [tick] so tests
     * drive it directly. The retention purge runs even with the comparator disabled: assessments keep
     * queueing rows (and their facts) either way, and a switched-off comparator must not mean the facts
     * are kept for ever.
     */
    @Suppress("TooGenericExceptionCaught") // Count the interrupted run and propagate its original queue failure.
    suspend fun runOnce(): Int {
        val counts = RunCounts()
        try {
            purgeExpiredFacts()
            if (!enabled) return 0
            drainBatches(counts)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(
                succeeded = counts.compared,
                failedByReason = mapOf("incomplete" to counts.incomplete, "queue" to 1),
            )
            throw failure
        }
        liveness?.recordRun(succeeded = counts.compared, failedByReason = mapOf("incomplete" to counts.incomplete))
        return counts.claimed
    }

    private suspend fun drainBatches(counts: RunCounts) {
        for (batchIndex in 0 until maxBatches) {
            val batch = service.runBatch(batchSize)
            counts.claimed += batch.claimed
            counts.compared += batch.compared
            counts.incomplete += batch.incomplete
            batch.queueFailure?.let { throw it }
            if (batch.claimed < batchSize) break
            if (batchIndex == maxBatches - 1) {
                log.infof(
                    "product shadow: backlog larger than %d inputs per run; continuing next tick",
                    batchSize * maxBatches,
                )
            }
        }
    }

    private class RunCounts {
        var claimed = 0
        var compared = 0
        var incomplete = 0
    }

    private suspend fun purgeExpiredFacts() {
        var erased = 0
        var batches = 0
        do {
            val n = queue.eraseExpiredFacts(factRetention, batchSize)
            erased += n
            batches++
        } while (n == batchSize && batches < maxBatches)
        if (erased > 0) log.infof("product shadow: erased frozen facts on %d rows older than %s", erased, factRetention)
    }

    companion object {
        const val WORKFLOW_NAME = "billing-product-shadow"
        private const val EXPECTED_INTERVAL_MINUTES = 5L
    }
}
