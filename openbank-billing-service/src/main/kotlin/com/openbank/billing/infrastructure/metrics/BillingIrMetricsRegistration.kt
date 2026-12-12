// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.metrics

import com.openbank.billing.application.usecase.IR_FACT_UNSUPPORTED_METRIC
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject

/**
 * Registers alerted counters at 0 when the service starts (`@Startup`: an `@ApplicationScoped` bean is
 * otherwise created on first use, which for these counters is the first event itself).
 *
 * Prometheus `increase()` needs a sample before the first increment: a series whose first scrape already
 * reads 1 yields an increase of 0, so `BillingProductIrFactUnsupported` would miss the first skip after
 * every pod start.
 */
@Startup
@ApplicationScoped
class BillingIrMetricsRegistration @Inject constructor(private val meters: MeterRegistry) {

    @PostConstruct
    fun register() {
        meters.counter(IR_FACT_UNSUPPORTED_METRIC)
    }
}
