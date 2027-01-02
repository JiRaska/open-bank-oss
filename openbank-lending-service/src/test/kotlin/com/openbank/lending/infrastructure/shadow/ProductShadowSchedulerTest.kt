// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.shadow

import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.shadow.InMemoryShadowQueue
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration

class ProductShadowSchedulerTest {
    private val purges = mutableListOf<Pair<Duration, Int>>()

    /** There is always another full batch to delete. */
    private val queue = object : RepaymentShadowQueuePort by InMemoryShadowQueue() {
        override suspend fun purgeFinished(maxAge: Duration, limit: Int): Int {
            purges += maxAge to limit
            return limit
        }
    }

    private fun scheduler(evidenceRetention: Duration) = ProductShadowScheduler(
        service = mockk { coEvery { eraseExpiredFacts(any(), any()) } returns 0 },
        queue = queue,
        domainMetrics = mockk(),
        enabled = false,
        batchSize = 50,
        maxBatches = 3,
        factRetention = Duration.ofDays(30),
        evidenceRetention = evidenceRetention,
    )

    @Test
    fun `finished rows are deleted in a bounded number of batches, with the comparator off too`() {
        runBlocking { scheduler(Duration.ofDays(180)).runOnce() }

        assertThat(purges).hasSize(3).containsOnly(Duration.ofDays(180) to 50)
    }

    @Test
    fun `evidence kept for less than a quarter refuses the boot`() {
        assertThatThrownBy { scheduler(Duration.ofDays(89)) }.isInstanceOf(IllegalArgumentException::class.java)
        scheduler(Duration.ofDays(90))
    }
}
