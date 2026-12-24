// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.shadow

import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.application.usecase.ProductShadowService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Runs lending's product-IR shadow (ADR-0352 phase 3) every few minutes, apart from every repayment. It
 * compares and counts and never posts, so it is on by default: a shadow that is off collects no evidence.
 *
 * `suspend`, never `runBlocking`: a plain @Scheduled method has no Vert.x context, and every reactive
 * query from it fails (rules.yaml scheduled_methods).
 */
@Startup
@ApplicationScoped
class ProductShadowScheduler(
    private val service: ProductShadowService,
    private val queue: RepaymentShadowQueuePort,
    domainMetrics: DomainMetrics,
    // No Kotlin defaults: with one, Arc uses the synthetic constructor and never applies the config.
    @ConfigProperty(name = "openbank.lending.product-shadow.enabled")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.lending.product-shadow.batch-size")
    private val batchSize: Int,
    @ConfigProperty(name = "openbank.lending.product-shadow.max-batches-per-run")
    private val maxBatches: Int,
    @ConfigProperty(name = "openbank.lending.product-shadow.fact-retention")
    private val factRetention: Duration,
) {
    private val log = Logger.getLogger(ProductShadowScheduler::class.java)

    // Only when enabled, so switching the shadow off does not report a stale workflow for ever.
    private val liveness: WorkflowLivenessRecorder? = if (enabled) {
        domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofMinutes(EXPECTED_INTERVAL_MINUTES))
    } else {
        null
    }

    @Scheduled(
        every = "{openbank.lending.product-shadow.every}",
        identity = WORKFLOW_NAME,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun tick() {
        runOnce()
    }

    /**
     * Erases expired amounts, then compares up to [maxBatches] batches. The erasure runs with the comparator
     * disabled too: repayments are captured either way, and their amounts must not be kept for ever.
     */
    suspend fun runOnce(): Int {
        eraseExpired()
        if (!enabled) return 0
        var total = 0
        for (batch in 1..maxBatches) {
            val claimed = service.runOnce(batchSize)
            total += claimed
            if (claimed < batchSize) break
            if (batch == maxBatches) log.infof("product shadow: more than %d inputs; continuing next tick", total)
        }
        liveness?.recordSuccess()
        return total
    }

    private suspend fun eraseExpired() {
        var erased = 0
        for (batch in 1..maxBatches) {
            val n = queue.eraseExpiredFacts(factRetention, batchSize)
            erased += n
            if (n < batchSize) break
        }
        if (erased > 0) log.infof("product shadow: erased the amounts of %d expired inputs", erased)
    }

    companion object {
        const val WORKFLOW_NAME = "lending-product-shadow"
        private const val EXPECTED_INTERVAL_MINUTES = 5L
    }
}
