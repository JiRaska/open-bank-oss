// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.tax

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * Registers the fail-safe tax-profile counter at boot.
 *
 * [PartyTaxProfileProvider] is lazy, so without this the series would first appear already at 1,
 * and a failure after a restart would look like no change to Prometheus.
 */
@Startup
@ApplicationScoped
internal class TaxProfileFailSafeMetrics(registry: MeterRegistry) {
    val failSafe: Counter = registry.counter(COUNTER)

    internal companion object {
        /** One per fail-safe resolution, see [PartyTaxProfileProvider]. */
        const val COUNTER = "openbank.interest.tax_profile_resolution.fail_safe.total"
    }
}
