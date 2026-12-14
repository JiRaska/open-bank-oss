// SPDX-License-Identifier: Apache-2.0

package com.openbank.swift.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.swift.application.usecase.SwiftSettlementRedriveService
import com.openbank.swift.application.usecase.SwiftSettlementRedriveService.Result
import com.openbank.swift.infrastructure.observability.SwiftSettlementMetrics
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.UUID

class SwiftSettlementRedriveSchedulerTest {

    @Test
    fun `counts bookings and failures while excluding lost claims`(): Unit = runBlocking {
        val service = mockk<SwiftSettlementRedriveService>()
        val domainMetrics = mockk<DomainMetrics>()
        val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val metrics = mockk<SwiftSettlementMetrics>(relaxed = true)
        every { domainMetrics.registerWorkflowLiveness("swift-settlement-redrive", any()) } returns recorder
        val ids = List(6) { UUID.randomUUID() }
        coEvery { service.due(20) } returns ids
        coEvery { service.redrive(ids[0]) } returns Result.SETTLED
        coEvery { service.redrive(ids[1]) } returns Result.RESCHEDULED
        coEvery { service.redrive(ids[2]) } throws IllegalStateException("message read failed")
        coEvery { service.redrive(ids[3]) } returns Result.NOT_CLAIMED
        coEvery { service.redrive(ids[4]) } returns Result.EXHAUSTED
        coEvery { service.redrive(ids[5]) } returns Result.LATE_COMPLETION
        val scheduler = SwiftSettlementRedriveScheduler(service, metrics, domainMetrics, enabled = true, batchSize = 20)
        scheduler.onStart(StartupEvent())

        scheduler.sweep()

        verify(exactly = 1) {
            recorder.recordRun(
                succeeded = 2,
                failedByReason = mapOf("rescheduled" to 1, "redrive_error" to 1, "exhausted" to 1),
            )
        }
        verify(exactly = 1) { metrics.unsettled(SwiftSettlementMetrics.SwiftOutcome.LATE_COMPLETION) }
    }
}
