// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.shadow

import com.openbank.billing.application.usecase.ProductShadowService
import com.openbank.billing.infrastructure.scheduler.ProductShadowScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class ProductShadowSchedulerTest {

    private val retention = Duration.ofDays(30)

    private fun idleService() = mockk<ProductShadowService>().also {
        coEvery { it.eraseExpiredFacts(any(), any()) } returns 0
    }

    private fun scheduler(service: ProductShadowService, enabled: Boolean = true) =
        ProductShadowScheduler(service, mockk(relaxed = true), enabled, batchSize = 2, maxBatches = 3, retention)

    @Test
    fun `drains until a short batch, never more than the per-run cap`(): Unit = runBlocking {
        val service = idleService()
        coEvery { service.runOnce(2) } returnsMany listOf(2, 2, 1)
        assertThat(scheduler(service).runOnce()).isEqualTo(5)
        val flooded = idleService()
        coEvery { flooded.runOnce(2) } returns 2
        assertThat(scheduler(flooded).runOnce()).isEqualTo(6)
        coVerify(exactly = 3) { flooded.runOnce(2) }
    }

    @Test
    fun `disabled does nothing`(): Unit = runBlocking {
        val service = idleService()
        assertThat(scheduler(service, enabled = false).runOnce()).isEqualTo(0)
        coVerify(exactly = 0) { service.runOnce(any()) }
    }

    @Test
    fun `fact retention is enforced every run, in capped batches, even with the comparator disabled`(): Unit =
        runBlocking {
            val service = mockk<ProductShadowService>()
            coEvery { service.eraseExpiredFacts(retention, 2) } returnsMany listOf(2, 1)
            scheduler(service, enabled = false).runOnce()
            coVerify(exactly = 2) { service.eraseExpiredFacts(retention, 2) }
            val flooded = mockk<ProductShadowService>()
            coEvery { flooded.eraseExpiredFacts(retention, 2) } returns 2
            scheduler(flooded, enabled = false).runOnce()
            coVerify(exactly = 3) { flooded.eraseExpiredFacts(retention, 2) }
        }
}
