// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class McpConnectionActivityRetentionJobTest {
    private val store = mockk<McpConnectionActivityStore>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns recorder }
    private val job = McpConnectionActivityRetentionJob(store, metrics)

    @Test
    fun `records the total activity rows deleted including the last partial batch`(): Unit = runBlocking {
        coEvery { store.purgeExpired(5_000) } returnsMany listOf(5_000, 3)

        job.purge()

        coVerify(exactly = 2) { store.purgeExpired(5_000) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 5_003) }
    }

    @Test
    fun `a later purge failure preserves committed rows and propagates`(): Unit = runBlocking {
        val failure = IllegalStateException("purge failed")
        coEvery { store.purgeExpired(5_000) } returns 5_000 andThenThrows failure

        assertThat(runCatching { job.purge() }.exceptionOrNull()).isSameAs(failure)

        coVerify(exactly = 2) { store.purgeExpired(5_000) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 5_000, failedByReason = mapOf("purge_failed" to 1)) }
    }

    @Test
    fun `a full batch does not extend the configured work bound`(): Unit = runBlocking {
        coEvery { store.purgeExpired(5_000) } returns 5_000

        job.purge()

        coVerify(exactly = 20) { store.purgeExpired(5_000) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 100_000) }
    }
}
