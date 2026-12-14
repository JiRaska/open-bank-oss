// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.usecase.ProductShadowService
import com.openbank.account.application.usecase.ProductShadowWork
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
 * Drives the account opening product-IR shadow (ADR-0352 §9) every few minutes, OFF the opening path:
 * first it enqueues committed, pinned openings that have no queue row yet, then it drains the queue.
 * Read-only towards accounts — it compares and counts, it never opens, refuses or edits an account —
 * so it is ON by default: a shadow that is off accrues none of the switch evidence §9 requires.
 *
 * `suspend`, never `runBlocking`: a plain @Scheduled method has no Vert.x context and every reactive
 * Panache call from it fails (rules.yaml scheduled_methods). Liveness (ADR-0237) is registered at boot
 * (`@Startup`) and only when enabled, so a deployment that turns the shadow off reports no stale workflow.
 */
@Startup
@ApplicationScoped
class ProductShadowScheduler(
    private val service: ProductShadowService,
    private val domainMetrics: DomainMetrics,
    // No Kotlin defaults (a defaulted @ConfigProperty constructor parameter makes Arc use the synthetic
    // constructor and never apply the config); application.yaml supplies every value.
    @ConfigProperty(name = "openbank.account.product-shadow.enabled")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.account.product-shadow.batch-size")
    private val batchSize: Int,
    @ConfigProperty(name = "openbank.account.product-shadow.max-batches-per-run")
    private val maxBatches: Int,
    @ConfigProperty(name = "openbank.account.product-shadow.lookback-days")
    private val lookbackDays: Long,
    /** The same value the `every` of [tick] reads, so the liveness expectation follows an override. */
    @ConfigProperty(name = "openbank.account.product-shadow.every")
    private val every: Duration,
    @ConfigProperty(name = "openbank.account.product-shadow.retention-days")
    private val retentionDays: Long,
) {

    private var liveness: WorkflowLivenessRecorder? = null
    private val log = Logger.getLogger(ProductShadowScheduler::class.java)

    /**
     * A DONE row purged before the intake window closes would be re-enqueued and compared (and counted)
     * again, so retention is clamped up to the lookback plus a margin. Logged, never a boot failure.
     */
    private val effectiveRetentionDays: Long = (lookbackDays + RETENTION_MARGIN_DAYS).let { floor ->
        if (retentionDays >= floor) {
            retentionDays
        } else {
            log.warnf(
                "product shadow: retention-days=%d is shorter than lookback-days=%d + %d; using %d",
                retentionDays,
                lookbackDays,
                RETENTION_MARGIN_DAYS,
                floor,
            )
            floor
        }
    }

    init {
        if (enabled) {
            liveness =
                domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, every)
        }
    }

    @Scheduled(
        every = "{openbank.account.product-shadow.every}",
        identity = "account-product-shadow",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun tick() {
        runOnce()
    }

    /** One run: purge, enqueue, then drain up to [maxBatches] batches. Returns the number of inputs claimed. */
    @Suppress("TooGenericExceptionCaught") // Record completed work before propagating a failed drain.
    suspend fun runOnce(): Int {
        if (!enabled) return 0
        purge()
        var completed = 0
        val failures = mutableMapOf<String, Int>()
        val claimed = try {
            service.intake(lookbackDays, batchSize * maxBatches)
            drain { work ->
                completed += work.comparisons
                work.failureReason?.let { failures.merge(it, 1) { count, increment -> count + increment } }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(succeeded = completed, failedByReason = failures + ("run_failed" to 1))
            throw failure
        }
        liveness?.recordRun(succeeded = completed, failedByReason = failures)
        return claimed
    }

    private suspend fun purge() {
        // Housekeeping must never stop the comparison or its liveness.
        runCatching { service.purge(effectiveRetentionDays) }.onFailure { e ->
            if (e is CancellationException || e is Error) throw e
            log.warnf("product shadow: purge failed (%s); continuing", e.javaClass.simpleName)
        }
    }

    private suspend fun drain(onSettled: (ProductShadowWork) -> Unit): Int {
        var total = 0
        repeat(maxBatches) {
            val n = service.runOnce(batchSize, onSettled)
            total += n
            if (n < batchSize) return total
        }
        log.infof("product shadow: backlog larger than %d inputs per run; continuing next tick", batchSize * maxBatches)
        return total
    }

    companion object {
        const val WORKFLOW_NAME = "account-product-shadow"
        const val RETENTION_MARGIN_DAYS = 7L
    }
}
