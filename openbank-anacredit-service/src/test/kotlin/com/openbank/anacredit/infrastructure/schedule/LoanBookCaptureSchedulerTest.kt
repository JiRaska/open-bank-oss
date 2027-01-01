// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.infrastructure.schedule

import com.openbank.anacredit.application.port.`in`.CaptureLoanExposuresUseCase
import com.openbank.anacredit.application.port.`in`.LoanCaptureResult
import com.openbank.anacredit.application.port.out.LoanBookPort
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Every run leaves an outcome, and only a complete month is a success. */
class LoanBookCaptureSchedulerTest {
    private val november = LocalDate.parse("2026-11-30")
    private val captures = mockk<CaptureLoanExposuresUseCase>()
    private val registry = SimpleMeterRegistry()
    private val scheduler = LoanBookCaptureScheduler(
        captures,
        mockk<LoanBookPort> { every { enabled } returns true },
        Clock.fixed(Instant.parse("2026-12-03T08:30:00Z"), ZoneOffset.UTC),
        DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>> {
                every { isResolvable } returns true
                every { get() } returns registry
            }
        },
    ).apply { onStart(StartupEvent()) }

    private fun outcomes() = registry.find(WorkflowLivenessMetrics.OUTCOMES).counters()
        .associate { it.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG) to it.count() }

    private fun captured(vararg loans: LoanExposure) = LoanCaptureResult(
        LoanExposureCapture(
            UUID.randomUUID(),
            november,
            OffsetDateTime.parse("2026-12-03T08:30:00Z"),
            2,
            loans.toList(),
        ),
        created = true,
    )

    private fun loan(type: CounterpartyType?) =
        LoanExposure(UUID.randomUUID(), UUID.randomUUID(), "CZK", onLoanBook = true, debtorType = type)

    @Test
    fun `a capture that fails is recorded as failed and still fails the run`(): Unit = runBlocking {
        coEvery { captures.capture(november) } throws IllegalStateException("no book")

        assertThrows<IllegalStateException> { scheduler.captureLastMonth() }

        assertThat(outcomes()).isEqualTo(mapOf("failed" to 1.0))
    }

    @Test
    fun `only a complete month is a success`(): Unit = runBlocking {
        coEvery { captures.capture(november) } returns
            captured(loan(CounterpartyType.NATURAL_PERSON), loan(null))
        scheduler.captureLastMonth()
        assertThat(outcomes()).isEqualTo(mapOf("degraded" to 1.0))

        coEvery { captures.capture(november) } returns
            captured(loan(CounterpartyType.NATURAL_PERSON), loan(CounterpartyType.NATURAL_PERSON))
        scheduler.captureLastMonth()
        assertThat(outcomes()).isEqualTo(mapOf("degraded" to 1.0, "succeeded" to 1.0))
    }
}
