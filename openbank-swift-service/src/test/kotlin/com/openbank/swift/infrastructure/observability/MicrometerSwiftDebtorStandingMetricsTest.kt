// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.observability

import com.openbank.swift.application.port.out.DebtorStandingOutcome
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MicrometerSwiftDebtorStandingMetricsTest {

    @Test
    fun `every outcome is registered at zero with the outcome as its only label`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerSwiftDebtorStandingMetrics().also { it.bindTo(registry) }

        val meters = registry.meters
        assertThat(meters.map { it.id.tags.map { tag -> tag.key } }).allMatch { it == listOf("outcome") }
        assertThat(meters.map { it.id.getTag("outcome") })
            .containsExactlyInAnyOrder(
                "allowed",
                "refused",
                "unavailable",
                "exhausted",
                "submission-reopened",
                "message-check-failed",
                "retry-error",
            )

        metrics.record(DebtorStandingOutcome.EXHAUSTED)
        val counts = DebtorStandingOutcome.entries.associateWith {
            registry.counter(MicrometerSwiftDebtorStandingMetrics.METRIC, "outcome", it.label).count()
        }
        assertThat(counts.filterValues { it > 0.0 }).containsExactly(
            java.util.Map.entry(DebtorStandingOutcome.EXHAUSTED, 1.0),
        )
    }
}
