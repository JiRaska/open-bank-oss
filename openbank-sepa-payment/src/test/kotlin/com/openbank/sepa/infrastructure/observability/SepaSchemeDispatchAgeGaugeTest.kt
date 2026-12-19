// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.observability

import com.openbank.sepa.application.port.out.SepaSchemeDispatchQuery
import com.openbank.sepa.application.port.out.SepaSchemeDispatchSnapshot
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SepaSchemeDispatchAgeGaugeTest {
    private val now = Instant.parse("2026-01-02T00:00:00Z")
    private val query = mockk<SepaSchemeDispatchQuery>()
    private val registry = SimpleMeterRegistry()
    private val gauge =
        SepaSchemeDispatchAgeGauge(query, registry, Clock.fixed(now, ZoneOffset.UTC), mockk(relaxed = true))
            .also { it.register() }

    private fun age(state: String) =
        registry.get(SepaSchemeDispatchAgeGauge.AGE_METRIC).tags("rail", "SEPA", "state", state).gauge().value()

    @Test
    fun `every state has a series that is unknown before the first query and then its own age`(): Unit = runBlocking {
        for (state in listOf("held", "unknown", "unsent")) assertThat(age(state)).isNaN()

        coEvery { query.snapshot() } returns
            SepaSchemeDispatchSnapshot(now.minusSeconds(900), now.minusSeconds(60), null)
        gauge.refresh()

        assertThat(age("held")).isEqualTo(900.0)
        assertThat(age("unknown")).isEqualTo(60.0)
        assertThat(age("unsent")).isZero()
    }
}
