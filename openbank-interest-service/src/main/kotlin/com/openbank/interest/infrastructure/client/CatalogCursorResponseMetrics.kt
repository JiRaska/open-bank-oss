// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * Owns the Catalog cursor authentication-response counters.
 *
 * `@Startup` registers both `status` series at boot, so a cold pod exposes them at 0 instead of
 * having no series until the first poll creates the lazily constructed client provider.
 */
@Startup
@ApplicationScoped
internal class CatalogCursorResponseMetrics(registry: MeterRegistry) {
    val unauthorized: Counter = registry.counter(RESPONSE_COUNTER, STATUS_TAG, "401")
    val forbidden: Counter = registry.counter(RESPONSE_COUNTER, STATUS_TAG, "403")

    internal companion object {
        const val RESPONSE_COUNTER = "openbank.interest.catalog.cursor.auth.responses"
        const val STATUS_TAG = "status"
    }
}
