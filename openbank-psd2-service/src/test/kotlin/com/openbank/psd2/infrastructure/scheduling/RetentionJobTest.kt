// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.scheduling

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.psd2.application.usecase.RetentionSettings
import com.openbank.psd2.infrastructure.persistence.PgRetention
import com.openbank.psd2.infrastructure.persistence.RetainedRecord
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What the retention job reports about itself (#15016); the SQL has its own test on a real database. */
class RetentionJobTest {
    private val records = mockk<PgRetention>()
    private val heartbeat = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns heartbeat }
    private val registry = SimpleMeterRegistry()

    init {
        coEvery { records.due(any(), YEARS) } returns 0
        coEvery { records.unfinished(any(), YEARS) } returns 0
        coEvery { records.delete(any(), YEARS, BATCH) } returns 0
    }

    @Test
    fun `switched off it asks the database nothing and has no series`(): Unit = runBlocking {
        job(enabled = "false", dryRun = "false").enforce()

        coVerify(exactly = 0) { records.due(any(), any()) }
        coVerify(exactly = 0) { records.delete(any(), any(), any()) }
        assertThat(registry.meters).isEmpty()
    }

    @Test
    fun `counting shows what is due, deletes nothing and has no heartbeat`(): Unit = runBlocking {
        coEvery { records.due(RetainedRecord.PAYMENT_ORDER, YEARS) } returns 7
        coEvery { records.unfinished(RetainedRecord.PAYMENT_ORDER, YEARS) } returns 2
        val job = job(dryRun = "true")
        assertThat(gauge("due")).describedAs("no number before the first count").isNaN()

        job.enforce()

        assertThat(gauge("due")).isEqualTo(7.0)
        assertThat(gauge("unfinished")).isEqualTo(2.0)
        coVerify(exactly = 0) { records.delete(any(), any(), any()) }
        verify(exactly = 0) { metrics.registerWorkflowLiveness(any(), any()) }
    }

    @Test
    fun `deleting goes on batch by batch, stops at the limit of a run and is counted`(): Unit = runBlocking {
        coEvery { records.delete(RetainedRecord.ACCOUNT_ACCESS, YEARS, BATCH) } returns BATCH
        coEvery { records.delete(RetainedRecord.PAYMENT_ORDER, YEARS, BATCH) } returnsMany listOf(BATCH, 1)

        job().enforce()

        coVerify(exactly = MAX_BATCHES) { records.delete(RetainedRecord.ACCOUNT_ACCESS, YEARS, BATCH) }
        coVerify(exactly = 2) { records.delete(RetainedRecord.PAYMENT_ORDER, YEARS, BATCH) }
        assertThat(registry.get("openbank.psd2.retention.deleted").tag("table", "payment_initiation").counter().count())
            .isEqualTo(BATCH + 1.0)
        verify(exactly = 1) { heartbeat.recordSuccess() }
    }

    @Test
    fun `a table that fails shows no number, holds back the heartbeat and lets the others run`(): Unit = runBlocking {
        val job = job()
        job.enforce()
        coEvery { records.delete(RetainedRecord.PAYMENT_ORDER, YEARS, BATCH) } throws IllegalStateException("down")

        job.enforce()

        assertThat(gauge("due")).isNaN()
        coVerify(exactly = 2) { records.delete(RetainedRecord.APPROVAL_REQUEST, YEARS, BATCH) }
        verify(exactly = 1) { heartbeat.recordSuccess() }
    }

    private fun job(enabled: String = "true", dryRun: String = "false") = RetentionJob(
        records,
        RetentionSettings(enabled, dryRun, YEARS, BATCH, MAX_BATCHES),
        metrics,
        registry,
    ).also { it.register(StartupEvent()) }

    private fun gauge(name: String): Double =
        registry.get("openbank.psd2.retention.$name").tag("table", "payment_initiation").gauge().value()

    private companion object {
        const val YEARS = 5
        const val BATCH = 10
        const val MAX_BATCHES = 3
    }
}
