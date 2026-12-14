// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fx.infrastructure.schedule

import com.openbank.fx.application.port.`in`.CnbIngestionResult
import com.openbank.fx.application.port.`in`.CnbRateIngestionUseCase
import com.openbank.fx.application.port.`in`.IngestCnbFixingCommand
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.FeedFetchOutcome
import com.openbank.libs.observability.FeedFetchRecorder
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDate

class CnbRateIngestionSchedulerTest {

    private val useCase = mockk<CnbRateIngestionUseCase>()
    private val metrics = mockk<DomainMetrics>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val feed = mockk<FeedFetchRecorder>(relaxed = true)
    private val scheduler = CnbRateIngestionScheduler(useCase, metrics)

    @BeforeEach
    fun registerMetrics() {
        every { metrics.registerWorkflowLiveness("fx-cnb-ingestion", Duration.ofDays(1)) } returns liveness
        every { metrics.registerFeedFetch("cnb-daily-fixing", Duration.ofDays(1)) } returns feed
        scheduler.onStart(StartupEvent())
    }

    @Test
    fun `ingestDailyFixing requests the latest fixing (no explicit date)`() {
        coEvery { useCase.ingest(IngestCnbFixingCommand(date = null)) } returns
            CnbIngestionResult(LocalDate.of(2026, 5, 30), 104, 3, 0, listOf("EUR", "USD", "GBP"))

        runBlocking { scheduler.ingestDailyFixing() }

        coVerify(exactly = 1) { useCase.ingest(IngestCnbFixingCommand(date = null)) }
        verify(exactly = 1) { feed.record(FeedFetchOutcome.FETCHED) }
        verify(exactly = 1) { liveness.recordRun(succeeded = 3) }
    }

    @Test
    fun `an unchanged fixing is a healthy run with no writes`() {
        coEvery { useCase.ingest(any()) } returns
            CnbIngestionResult(LocalDate.of(2026, 5, 30), 104, 0, 3, emptyList())

        runBlocking { scheduler.ingestDailyFixing() }

        verify(exactly = 1) { feed.record(FeedFetchOutcome.FETCHED) }
        verify(exactly = 1) { liveness.recordRun(succeeded = 0) }
    }

    @Test
    fun `a fixing without configured currencies records a failed workflow`() {
        coEvery { useCase.ingest(any()) } returns
            CnbIngestionResult(LocalDate.of(2026, 5, 30), 104, 0, 0, emptyList())

        runBlocking { scheduler.ingestDailyFixing() }

        verify(exactly = 1) { feed.record(FeedFetchOutcome.EMPTY) }
        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `ingestDailyFixing records and swallows a use-case failure`() {
        coEvery { useCase.ingest(any()) } throws IllegalArgumentException("invalid fixing")

        runBlocking { scheduler.ingestDailyFixing() }

        coVerify(exactly = 1) { useCase.ingest(any()) }
        verify(exactly = 1) { feed.record(FeedFetchOutcome.PARSE_ERROR) }
        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
    }

    @Test
    fun `cancellation exits without recording an outcome`() {
        val cancelled = CancellationException("run cancelled")
        coEvery { useCase.ingest(any()) } throws cancelled

        val thrown = runBlocking { runCatching { scheduler.ingestDailyFixing() }.exceptionOrNull() }

        assertThat(thrown).isSameAs(cancelled)
        verify { listOf(feed, liveness) wasNot Called }
    }
}
