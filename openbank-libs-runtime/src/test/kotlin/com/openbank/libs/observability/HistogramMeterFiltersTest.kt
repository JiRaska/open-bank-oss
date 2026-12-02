// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.observability

import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class HistogramMeterFiltersTest {

    private val filter = HistogramMeterFilters().exemplarHistogramFilter()

    private fun timerId(name: String) = Meter.Id(name, Tags.empty(), null, null, Meter.Type.TIMER)

    @Test
    fun `enables percentile histogram buckets for the http server timer`() {
        val configured = filter.configure(timerId("http.server.requests"), DistributionStatisticConfig.DEFAULT)

        assertThat(configured!!.isPercentileHistogram).isTrue()
    }

    @Test
    fun `enables percentile histogram buckets for the domain payment processing timer`() {
        val configured =
            filter.configure(timerId("openbank.payment.processing.duration"), DistributionStatisticConfig.DEFAULT)

        assertThat(configured!!.isPercentileHistogram).isTrue()
    }

    @Test
    fun `leaves every other meter untouched`() {
        val original = DistributionStatisticConfig.DEFAULT

        val configured = filter.configure(timerId("openbank.outbox.backlog"), original)

        assertThat(configured).isSameAs(original)
        assertThat(configured!!.isPercentileHistogram).isNotEqualTo(true)
    }

    @Test
    fun `keeps caller overrides when merging the histogram config`() {
        val original = DistributionStatisticConfig.builder()
            .percentilePrecision(3)
            .build()
            .merge(DistributionStatisticConfig.DEFAULT)

        val configured = filter.configure(timerId("http.server.requests"), original)

        assertThat(configured!!.isPercentileHistogram).isTrue()
        assertThat(configured.percentilePrecision).isEqualTo(3)
    }

    @Test
    fun `publishes an exact 1s SLO bucket on the http server timer`() {
        val registry = SimpleMeterRegistry()
        registry.config().meterFilter(filter)
        val timer = Timer.builder("http.server.requests").register(registry)

        timer.record(Duration.ofMillis(990))
        timer.record(Duration.ofMillis(1010))

        val oneSecond = timer.takeSnapshot().histogramCounts()
            .single { it.bucket(java.util.concurrent.TimeUnit.SECONDS) == 1.0 }
        assertThat(oneSecond.count()).isEqualTo(1.0)
    }

    @Test
    fun `adds the SLO bucket only to the http server timer`() {
        val configured =
            filter.configure(timerId("openbank.payment.processing.duration"), DistributionStatisticConfig.DEFAULT)

        assertThat(configured!!.serviceLevelObjectiveBoundaries).isNull()
    }

    @Test
    fun `keeps a service's own SLO boundaries next to the 1s one`() {
        val half = Duration.ofMillis(500).toNanos().toDouble()
        val original = DistributionStatisticConfig.builder()
            .serviceLevelObjectives(half)
            .build()
            .merge(DistributionStatisticConfig.DEFAULT)

        val configured = filter.configure(timerId("http.server.requests"), original)

        assertThat(configured!!.serviceLevelObjectiveBoundaries!!.toList())
            .containsExactly(half, Duration.ofSeconds(1).toNanos().toDouble())
    }
}
