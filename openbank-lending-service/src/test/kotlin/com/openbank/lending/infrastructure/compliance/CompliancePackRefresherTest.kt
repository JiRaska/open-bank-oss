// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.compliance

import com.openbank.lending.application.port.out.CompliancePackActivationRepository
import com.openbank.lending.infrastructure.persistence.entity.CompliancePackActivationEntity
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.lending.compliance.PackActivationException
import com.openbank.libs.lending.compliance.PackProductType
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate

class CompliancePackRefresherTest {
    private val activations = mockk<CompliancePackActivationRepository>()
    private val registry = CompliancePackRegistry()
    private val metrics = mockk<DomainMetrics>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val refresher = CompliancePackRefresher(activations, registry, metrics)

    @BeforeEach
    fun register() {
        every { metrics.registerWorkflowLiveness("lending-compliance-pack-refresh", any()) } returns recorder
        refresher.onStart(StartupEvent())
    }

    @Test
    fun `a corrupt activation degrades the refresh without hiding a later approved pack`(): Unit = runBlocking {
        every { activations.findActivated() } returns Uni.createFrom().item(
            listOf(activation("{not-json}"), activation(CZ_PACK)),
        )

        refresher.refresh()

        assertThat(registry.activePack("CZ", PackProductType.CONSUMER_CREDIT, LocalDate.of(2026, 8, 15))).isNotNull()
        verify(exactly = 1) { recorder.recordRun(succeeded = 1, failedByReason = mapOf("unreadable_activation" to 1)) }
    }

    @Test
    fun `re-reading an already loaded approval reports nothing to do`(): Unit = runBlocking {
        every { activations.findActivated() } returns Uni.createFrom().item(listOf(activation(CZ_PACK)))

        refresher.refresh()
        refresher.refresh()

        verify(exactly = 1) { recorder.recordRun(succeeded = 1, failedByReason = mapOf("unreadable_activation" to 0)) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 0, failedByReason = mapOf("unreadable_activation" to 0)) }
    }

    @Test
    fun `a same-operator approval rejects the snapshot without activating a valid sibling`(): Unit = runBlocking {
        val valid = activation(CZ_PACK)
        val invalid = activation(CZ_PACK).apply { decidedBy = proposedBy }
        every { activations.findActivated() } returns Uni.createFrom().item(listOf(valid, invalid))

        val failure = runCatching { refresher.refresh() }.exceptionOrNull()

        assertThat(failure).isInstanceOf(PackActivationException::class.java)
        assertThat(registry.allActive(LocalDate.of(2026, 8, 15))).isEmpty()
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { recorder.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `a storage read failure is recorded and propagates`(): Unit = runBlocking {
        val failure = IllegalStateException("activation storage unavailable")
        every { activations.findActivated() } returns Uni.createFrom().failure(failure)

        val observed = runCatching { refresher.refresh() }.exceptionOrNull()

        assertThat(observed)
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("activation storage unavailable")
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        every { activations.findActivated() } returns Uni.createFrom().failure(cancelled)

        val observed = runCatching { refresher.refresh() }.exceptionOrNull()

        assertThat(observed)
            .isInstanceOf(CancellationException::class.java)
            .hasMessage("run cancelled")
        verify { recorder wasNot Called }
    }

    private fun activation(json: String) = CompliancePackActivationEntity().apply {
        payload = json
        proposedBy = "maker"
        decidedBy = "checker"
    }

    private companion object {
        const val CZ_PACK = """
            {
              "jurisdiction": "CZ",
              "productType": "CONSUMER_CREDIT",
              "version": 1,
              "effectiveFrom": "2026-08-01",
              "coolingOffDays": 14,
              "aprDisclosure": { "label": "RPSN", "locale": "cs-CZ" },
              "terminationRules": { "noticePeriodDays": 30, "permittedGrounds": ["DEFAULT_DPD"] }
            }
        """
    }
}
