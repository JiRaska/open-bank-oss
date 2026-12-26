// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.schedule

import com.openbank.libs.observability.DomainMetrics
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Duration

class DisputeRefundSchedulerTest {
    private val metrics = mockk<DomainMetrics>(relaxed = true)
    private val interval = Duration.ofSeconds(10)

    @Test
    fun `a pod without a schedule registers no heartbeat`() {
        scheduler(scheduled = false).register()

        verify(exactly = 0) { metrics.registerWorkflowLiveness(any(), any()) }
    }

    @Test
    fun `a pod that runs the schedule registers the heartbeat`() {
        scheduler(scheduled = true).register()

        verify(exactly = 1) { metrics.registerWorkflowLiveness("dispute-refund", interval) }
    }

    private fun scheduler(scheduled: Boolean) =
        DisputeRefundScheduler(mockk(), metrics, enabled = false, interval = interval, scheduled = scheduled)
}
