// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.infrastructure.persistence.repository.McpOAuthHandoffStore
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class McpOAuthHandoffCleanupJobTest {
    @Test
    fun `records deleted rows empty cleanup and failed cleanup separately`(): Unit = runBlocking {
        val handoffs = mockk<McpOAuthHandoffStore>()
        val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val metrics = mockk<DomainMetrics>()
        every { metrics.registerWorkflowLiveness("mcp-native-handoff-retention", any()) } returns recorder
        val job = McpOAuthHandoffCleanupJob(handoffs, metrics)
        coEvery { handoffs.purgeExpired(limit = 1_000) } returnsMany listOf(3, 0)
        job.purge()
        job.purge()

        coEvery { handoffs.purgeExpired(limit = 1_000) } throws IllegalStateException("cleanup failed")
        assertThrows<IllegalStateException> { job.purge() }

        verify(exactly = 1) { recorder.recordRun(succeeded = 3) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 0) }
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }
}
