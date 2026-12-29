// SPDX-License-Identifier: Apache-2.0

package com.openbank.swift.infrastructure.observability

import com.openbank.swift.application.port.out.SwiftSchemeDispatchQuery
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SwiftSchemeDispatchAgeGaugeTest {
    private val now = Instant.parse("2026-01-02T00:00:00Z")
    private val query = mockk<SwiftSchemeDispatchQuery>()
    private val registry = SimpleMeterRegistry()
    private val gauge =
        SwiftSchemeDispatchAgeGauge(query, registry, Clock.fixed(now, ZoneOffset.UTC), mockk(relaxed = true))
            .also { it.register() }

    private fun age() = registry.get(SwiftSchemeDispatchAgeGauge.AGE_METRIC)
        .tags("rail", "SWIFT", "state", "held").gauge().value()

    @Test
    fun `the age is unknown before the first query, then that of the oldest held message, then zero`(): Unit =
        runBlocking {
            assertThat(age()).isNaN()
            coEvery { query.oldestHeldAt() } returns now.minusSeconds(1_200)
            gauge.refresh()
            assertThat(age()).isEqualTo(1_200.0)
            coEvery { query.oldestHeldAt() } returns null
            gauge.refresh()
            assertThat(age()).isZero()
        }
}
