// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.scheduler

import com.openbank.interest.infrastructure.catalog.CatalogInterestProfileSynchronizer
import com.openbank.interest.infrastructure.catalog.CatalogInterestSyncOutcome
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CatalogInterestSnapshotSchedulerTest {
    private val synchronizer = mockk<CatalogInterestProfileSynchronizer>()
    private val config = mockk<CatalogInterestSnapshotConfig>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val domainMetrics = mockk<DomainMetrics> {
        every { registerWorkflowLiveness(any(), any()) } returns liveness
    }

    @Test
    fun `only an applied catalog event records a successful unit`(): Unit = runBlocking {
        every { synchronizer.synchronizeOne() } returnsMany listOf(
            Uni.createFrom().item(CatalogInterestSyncOutcome.IDLE),
            Uni.createFrom().item(CatalogInterestSyncOutcome.SKIPPED),
            Uni.createFrom().item(CatalogInterestSyncOutcome.UNCHANGED),
            Uni.createFrom().item(CatalogInterestSyncOutcome.REJECTED),
            Uni.createFrom().item(CatalogInterestSyncOutcome.APPLIED),
        )
        val scheduler = startedScheduler()

        repeat(5) { scheduler.synchronize() }

        verifySequence {
            liveness.recordRun(WorkflowOutcome.NothingToDo)
            liveness.recordRun(WorkflowOutcome.NothingToDo)
            liveness.recordRun(WorkflowOutcome.NothingToDo)
            liveness.recordRun(WorkflowOutcome.Failed)
            liveness.recordRun(succeeded = 1)
        }
    }

    @Test
    fun `recovers an ordinary sync failure for the next tick and records the failed outcome`(): Unit = runBlocking {
        every { synchronizer.synchronizeOne() } returns Uni.createFrom().failure(IllegalStateException("catalog down"))
        val scheduler = startedScheduler()

        scheduler.synchronize()

        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any()) }
    }

    @Test
    fun `cancellation propagates and records no outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("poll cancelled")
        every { synchronizer.synchronizeOne() } returns Uni.createFrom().failure(cancelled)
        val scheduler = startedScheduler()

        val observed = runCatching { scheduler.synchronize() }.exceptionOrNull()

        assertThat(observed).isInstanceOf(CancellationException::class.java).hasMessage("poll cancelled")
        verify { liveness wasNot Called }
    }

    private fun startedScheduler(): CatalogInterestSnapshotScheduler {
        every { config.enabled() } returns true
        return CatalogInterestSnapshotScheduler(synchronizer, config, domainMetrics).apply { onStart(StartupEvent()) }
    }
}
