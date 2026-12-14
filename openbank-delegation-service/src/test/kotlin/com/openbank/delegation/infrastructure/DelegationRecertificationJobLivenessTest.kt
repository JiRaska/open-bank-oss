// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.DelegationRecertificationRepository
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class DelegationRecertificationJobLivenessTest {

    private val grants = mockk<DelegationRepository>()
    private val cycles = mockk<DelegationRecertificationRepository>()
    private val metrics = mockk<DomainMetrics>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val job = DelegationRecertificationJob(
        grants,
        cycles,
        Clock.fixed(Instant.parse("2026-09-08T08:00:00Z"), ZoneOffset.UTC),
        metrics,
    )

    @BeforeEach
    fun register() {
        every { metrics.registerWorkflowLiveness(any(), any()) } returns liveness
        job.registerLiveness(StartupEvent())
    }

    @Test
    fun `a grant without a new cycle counts as no work`(): Unit = runBlocking {
        val grant = grant()
        coEvery { grants.findActiveWithRecertificationAudience() } returns listOf(grant)
        coEvery { cycles.createDueIfNeeded(grant.id, any()) } returns null

        job.materializeDueReviews()

        verify(exactly = 1) { metrics.registerWorkflowLiveness("delegation-recertification-sweep", any()) }
        verify(exactly = 1) { liveness.recordRun(succeeded = 0) }
    }

    @Test
    fun `a failed sweep records no completed cycles`(): Unit = runBlocking {
        coEvery { grants.findActiveWithRecertificationAudience() } throws IllegalStateException("db down")

        job.materializeDueReviews()

        verify(exactly = 1) { liveness.recordRun(succeeded = 0, failedByReason = mapOf("sweep" to 1)) }
    }

    @Test
    fun `a created cycle still counts when a later grant fails`(): Unit = runBlocking {
        val first = grant()
        val second = grant()
        coEvery { grants.findActiveWithRecertificationAudience() } returns listOf(first, second)
        coEvery { cycles.createDueIfNeeded(first.id, any()) } returns mockk()
        coEvery { cycles.createDueIfNeeded(second.id, any()) } throws IllegalStateException("db down")

        job.materializeDueReviews()

        verify(exactly = 1) { liveness.recordRun(succeeded = 1, failedByReason = mapOf("sweep" to 1)) }
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("sweep cancelled")
        coEvery { grants.findActiveWithRecertificationAudience() } throws cancelled

        assertThat(runCatching { job.materializeDueReviews() }.exceptionOrNull()).isSameAs(cancelled)

        verify { liveness wasNot Called }
    }

    private fun grant(): DelegationGrant = mockk<DelegationGrant>().also {
        every { it.id } returns UUID.randomUUID()
    }
}
