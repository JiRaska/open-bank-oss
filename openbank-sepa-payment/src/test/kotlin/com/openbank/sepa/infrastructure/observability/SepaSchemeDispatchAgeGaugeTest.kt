// SPDX-License-Identifier: Apache-2.0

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

    private fun gauge(submissionEnabled: Boolean) = SepaSchemeDispatchAgeGauge(
        query,
        registry,
        Clock.fixed(now, ZoneOffset.UTC),
        mockk(relaxed = true),
        submissionEnabled,
    ).also { it.register() }

    private fun value(metric: String, state: String): Double? =
        registry.find(metric).tags("rail", "SEPA", "state", state).gauge()?.value()

    private fun age(state: String) = value(SepaSchemeDispatchAgeGauge.AGE_METRIC, state)

    private fun payments(state: String) = value(SepaSchemeDispatchAgeGauge.PAYMENTS_METRIC, state)

    private fun switch() = registry.get(SepaSchemeDispatchAgeGauge.SWITCH_METRIC).tag("rail", "SEPA").gauge().value()

    @Test
    fun `every state is unknown before the first query and then has its own age and number`(): Unit = runBlocking {
        val gauge = gauge(submissionEnabled = true)
        for (state in listOf("held", "unknown", "unsent")) {
            assertThat(age(state)).isNaN()
            assertThat(payments(state)).isNaN()
        }

        coEvery { query.snapshot(now.minus(SepaSchemeDispatchAgeGauge.OVERDUE)) } returns
            SepaSchemeDispatchSnapshot(now.minusSeconds(900), now.minusSeconds(60), null, 2, 3, 0)
        gauge.refresh()

        assertThat(listOf("held", "unknown", "unsent").map(::age)).containsExactly(900.0, 60.0, 0.0)
        assertThat(listOf("held", "unknown", "unsent").map(::payments)).containsExactly(2.0, 3.0, 0.0)
        assertThat(switch()).isEqualTo(1.0)
    }

    @Test
    fun `unsent payments are not exported while submission is switched off`() {
        gauge(submissionEnabled = false)

        assertThat(age("unsent")).isNull()
        assertThat(payments("unsent")).isNull()
        assertThat(age("held")).isNotNull()
        assertThat(age("unknown")).isNotNull()
        assertThat(switch()).isZero()
    }
}
