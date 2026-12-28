// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.observability

import com.openbank.swift.application.port.out.SwiftScreeningHoldQuery
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SwiftScreeningAgeGaugeTest {
    private val now = Instant.parse("2026-01-02T00:00:00Z")
    private val query = mockk<SwiftScreeningHoldQuery>()
    private val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val gauge =
        SwiftScreeningAgeGauge(query, registry, Clock.fixed(now, ZoneOffset.UTC), mockk(relaxed = true))
            .also { it.register() }

    private fun age(state: String) = registry.get(SwiftScreeningAgeGauge.AGE_METRIC).tag("state", state).gauge().value()

    @Test
    fun `each age is unknown first, then its own, then zero, under the names the alerts read`(): Unit = runBlocking {
        assertThat(age("held")).isNaN()
        assertThat(age("case-pending")).isNaN()
        coEvery { query.oldestHeldSince() } returns now.minusSeconds(HELD_SECONDS)
        coEvery { query.oldestNotClearableSince() } returns now.minusSeconds(NOT_CLEARABLE_SECONDS)
        coEvery { query.oldestUnopenedSince() } returns null
        gauge.refresh()
        assertThat(registry.scrape())
            .contains("""openbank_swift_screening_oldest_age_seconds{state="held",} 7200.0""")
            .contains("""openbank_swift_screening_oldest_age_seconds{state="not-clearable",} 600.0""")
            .contains("""openbank_swift_screening_oldest_age_seconds{state="case-pending",} 0.0""")
        coEvery { query.oldestHeldSince() } returns null
        gauge.refresh()
        assertThat(age("held")).isZero()
    }

    private companion object {
        const val HELD_SECONDS = 7_200L
        const val NOT_CLEARABLE_SECONDS = 600L
    }
}
