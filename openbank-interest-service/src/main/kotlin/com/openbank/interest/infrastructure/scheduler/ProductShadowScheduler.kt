// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.scheduler

import com.openbank.interest.application.port.out.InterestIrDecisionPort
import com.openbank.interest.application.usecase.InterestIrDecisionService
import com.openbank.interest.application.usecase.ProductShadowService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

/**
 * Drives the interest product-IR shadow (ADR-0352 phase 3) every few minutes, off the posting path:
 * first it enqueues committed accruals and capitalisations that have no queue row yet, then it drains
 * the queue. Read-only towards money — it compares and counts, it never posts — so it is ON by default:
 * a shadow that is off accrues none of the switch evidence ADR-0352 §9 requires.
 *
 * `suspend`, never `runBlocking`: a plain @Scheduled method has no Vert.x context and every reactive
 * Panache call from it fails (rules.yaml scheduled_methods). Liveness (ADR-0237) is registered at boot
 * and only when enabled, so a deployment that turns the shadow off does not report a stale workflow.
 */
@Startup
@ApplicationScoped
class ProductShadowScheduler(
    private val service: ProductShadowService,
    private val irDecision: InterestIrDecisionPort,
    private val domainMetrics: DomainMetrics,
    // No Kotlin defaults (a defaulted @ConfigProperty constructor parameter makes Arc use the synthetic
    // constructor and never apply the config); application.yaml supplies every value.
    @ConfigProperty(name = "openbank.interest.product-shadow.enabled")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.interest.product-shadow.batch-size")
    private val batchSize: Int,
    @ConfigProperty(name = "openbank.interest.product-shadow.max-batches-per-run")
    private val maxBatches: Int,
    @ConfigProperty(name = "openbank.interest.product-shadow.lookback-days")
    private val lookbackDays: Long,
) {

    private var liveness: WorkflowLivenessRecorder? = null
    private val log = Logger.getLogger(ProductShadowScheduler::class.java)

    init {
        if (enabled) {
            liveness =
                domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofMinutes(EXPECTED_INTERVAL_MINUTES))
        }
    }

    @Scheduled(
        every = "{openbank.interest.product-shadow.every}",
        identity = "interest-product-shadow",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun tick() {
        runOnce()
    }

    /**
     * `decision-mode: ir`: verify and preflight every pinned revision off the posting path, so the accrual
     * and capitalisation transactions only ever read an already verified IR (ADR-0352 §4, §9). Its own tick,
     * apart from [tick]: a preload failure can never stop shadow intake or its liveness, and an `every`
     * trigger fires as soon as the scheduler starts, so the first accrual after a deploy finds the revisions
     * loaded. A no-op in `shadow` mode. Per-revision failures are isolated and counted inside [preload]; a
     * failure to even list the pins is logged and retried next tick.
     */
    @Scheduled(
        every = "{openbank.interest.product-shadow.every}",
        identity = "interest-product-ir-preload",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun preloadTick() {
        preload()
    }

    /** One preload pass; split from [preloadTick] so tests drive it directly. Returns the eligible revisions. */
    @Suppress("TooGenericExceptionCaught") // never let a preload failure escape into the scheduler
    suspend fun preload(): Int {
        val ir = irDecision as? InterestIrDecisionService ?: return 0
        return try {
            ir.preload()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            log.errorf(e, "product IR preload failed; retried next tick")
            0
        }
    }

    /** One run: enqueue, then drain up to [maxBatches] batches. Split from [tick] so tests drive it directly. */
    @Suppress("TooGenericExceptionCaught") // Keep observed progress before propagating a failed intake or drain.
    suspend fun runOnce(): Int {
        if (!enabled) return 0
        var claimed = 0
        var compared = 0
        var incomplete = 0
        var queueFailure: Exception? = null
        try {
            service.intake(lookbackDays, batchSize * maxBatches)
            for (batchIndex in 0 until maxBatches) {
                val batch = service.runBatch(batchSize)
                claimed += batch.claimed
                compared += batch.compared
                incomplete += batch.incomplete
                queueFailure = batch.queueFailure
                if (queueFailure != null || batch.claimed < batchSize) break
                if (batchIndex == maxBatches - 1) {
                    log.infof(
                        "product shadow: backlog larger than %d inputs per run; continuing next tick",
                        batchSize * maxBatches,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            queueFailure = failure
        }
        liveness?.recordRun(
            succeeded = compared,
            failedByReason = mapOf("incomplete" to incomplete, "queue" to if (queueFailure == null) 0 else 1),
        )
        queueFailure?.let { throw it }
        return claimed
    }

    companion object {
        const val WORKFLOW_NAME = "interest-product-shadow"
        private const val EXPECTED_INTERVAL_MINUTES = 5L
    }
}
