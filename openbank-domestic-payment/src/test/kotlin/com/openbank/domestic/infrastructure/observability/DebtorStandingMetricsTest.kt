// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.observability

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DebtorStandingMetricsTest {

    /** An alert on `increase()` cannot see the first event of a series that did not exist before it. */
    @Test
    fun `every series exists at zero before anything is recorded, labelled by rail and outcome only`() {
        val registry = SimpleMeterRegistry()

        DebtorStandingMetrics().bindTo(registry)

        val series = registry.meters.map { meter -> meter.id.name to meter.id.tags.associate { it.key to it.value } }
        assertThat(series).containsExactlyInAnyOrder(
            DebtorStandingMetrics.CHECKS_METRIC to mapOf("rail" to "DOMESTIC", "outcome" to "may_debit"),
            DebtorStandingMetrics.CHECKS_METRIC to mapOf("rail" to "DOMESTIC", "outcome" to "may_not_debit"),
            DebtorStandingMetrics.CHECKS_METRIC to mapOf("rail" to "DOMESTIC", "outcome" to "unavailable"),
            DebtorStandingMetrics.GIVEN_UP_METRIC to mapOf("rail" to "DOMESTIC"),
        )
        assertThat(registry.meters.flatMap { it.measure() }.map { it.value }).containsOnly(0.0)
    }
}
