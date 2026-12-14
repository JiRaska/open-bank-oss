// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.shadow

import com.openbank.billing.application.port.out.ProductShadowQueuePort
import com.openbank.billing.application.usecase.ProductShadowService
import com.openbank.billing.application.usecase.ProductShadowService.BatchResult
import com.openbank.billing.infrastructure.scheduler.ProductShadowScheduler
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class ProductShadowSchedulerTest {

    private val retention = Duration.ofDays(30)

    private fun idleQueue() = mockk<ProductShadowQueuePort>().also {
        coEvery { it.eraseExpiredFacts(any(), any()) } returns 0
    }

    private fun scheduler(
        service: ProductShadowService,
        enabled: Boolean = true,
        queue: ProductShadowQueuePort = idleQueue(),
        domainMetrics: DomainMetrics = mockk(relaxed = true),
    ) = ProductShadowScheduler(service, queue, domainMetrics, enabled, batchSize = 2, maxBatches = 3, retention)

    @Test
    fun `drains until a short batch, never more than the per-run cap`(): Unit = runBlocking {
        val service = mockk<ProductShadowService>()
        coEvery { service.runBatch(2) } returnsMany listOf(
            BatchResult(claimed = 2, compared = 2, incomplete = 0),
            BatchResult(claimed = 2, compared = 2, incomplete = 0),
            BatchResult(claimed = 1, compared = 1, incomplete = 0),
        )
        assertThat(scheduler(service).runOnce()).isEqualTo(5)
        val flooded = mockk<ProductShadowService>()
        coEvery { flooded.runBatch(2) } returns BatchResult(claimed = 2, compared = 2, incomplete = 0)
        assertThat(scheduler(flooded).runOnce()).isEqualTo(6)
        coVerify(exactly = 3) { flooded.runBatch(2) }
    }

    @Test
    fun `a queue failure after one comparison records degradation and propagates the same error`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        val service = mockk<ProductShadowService>()
        val queueFailure = IllegalStateException("queue write failed")
        coEvery { service.runBatch(2) } returns
            BatchResult(claimed = 2, compared = 1, incomplete = 0, queueFailure = queueFailure)
        val scheduler = scheduler(service, domainMetrics = DomainMetrics().apply { registryInstance = instance })

        val failure = runCatching { scheduler.runOnce() }.exceptionOrNull()

        assertThat(failure).isSameAs(queueFailure)
        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, ProductShadowScheduler.WORKFLOW_NAME).counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(outcome.count()).isEqualTo(1.0)
        val success = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, ProductShadowScheduler.WORKFLOW_NAME).gauge()?.value()
        assertThat(success).isEqualTo(0.0)
    }

    @Test
    fun `disabled does nothing`(): Unit = runBlocking {
        val service = mockk<ProductShadowService>()
        assertThat(scheduler(service, enabled = false).runOnce()).isEqualTo(0)
        coVerify(exactly = 0) { service.runBatch(any()) }
    }

    @Test
    fun `fact retention is enforced every run, in capped batches, even with the comparator disabled`(): Unit =
        runBlocking {
            val service = mockk<ProductShadowService>()
            val queue = mockk<ProductShadowQueuePort>()
            coEvery { queue.eraseExpiredFacts(retention, 2) } returnsMany listOf(2, 1)
            scheduler(service, enabled = false, queue = queue).runOnce()
            coVerify(exactly = 2) { queue.eraseExpiredFacts(retention, 2) }
            val flooded = mockk<ProductShadowQueuePort>()
            coEvery { flooded.eraseExpiredFacts(retention, 2) } returns 2
            scheduler(service, enabled = false, queue = flooded).runOnce()
            coVerify(exactly = 3) { flooded.eraseExpiredFacts(retention, 2) }
        }
}
