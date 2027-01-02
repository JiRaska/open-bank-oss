// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.interest.infrastructure.catalog

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * Counts published deposit revisions whose rate interest-service did not take over. The run itself
 * succeeds, so the liveness of the synchronization says nothing about them.
 *
 * `@Startup` registers the series at 0. A rejection before the first scrape is still invisible to
 * `increase()`, so the alert also looks at the counter of a young process.
 */
@Startup
@ApplicationScoped
internal class CatalogRateRejectionMetrics(registry: MeterRegistry) {
    val rejected: Counter = registry.counter(REJECTED_COUNTER)

    internal companion object {
        const val REJECTED_COUNTER = "openbank.interest.catalog.rate.rejected"
    }
}
