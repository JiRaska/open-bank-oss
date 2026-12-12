// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing

import com.openbank.billing.application.usecase.IR_FACT_UNSUPPORTED_METRIC
import com.openbank.billing.infrastructure.metrics.BillingIrMetricsRegistration
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.quarkus.runtime.Startup
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The fact-unsupported alert reads `increase()`, which cannot see the first increment of a series that
 * had no zero sample. These pin that the counter exists at 0 before any skip, and that the bean is eager.
 */
class BillingIrMetricsRegistrationTest {

    @Test
    fun `registers the fact-unsupported counter at zero`() {
        val registry = SimpleMeterRegistry()

        BillingIrMetricsRegistration(registry).register()

        val counter = registry.find(IR_FACT_UNSUPPORTED_METRIC).counter()
        assertThat(counter).isNotNull
        assertThat(counter!!.count()).isEqualTo(0.0)
    }

    @Test
    fun `is created at boot, not on first use`() {
        assertThat(BillingIrMetricsRegistration::class.java.isAnnotationPresent(Startup::class.java)).isTrue()
    }
}
