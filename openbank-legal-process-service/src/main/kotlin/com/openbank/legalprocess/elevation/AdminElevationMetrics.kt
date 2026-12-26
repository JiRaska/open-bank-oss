// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * `openbank_legal_admin_elevation_requests_total{access}`: requests admitted under an elevation, by this
 * service's filter or on behalf of account-service and balance-service, before they are handled.
 * Registered at 0 for both access values at BOOT (`@Startup`), so the alert's increase() sees the
 * very first elevated request instead of losing it to a series that did not exist yet.
 */
@Startup
@ApplicationScoped
internal class AdminElevationMetrics(registry: MeterRegistry) {
    private val counters: Map<ElevationAccess, Counter> = ElevationAccess.entries.associateWith {
        Counter.builder("openbank.legal.admin.elevation.requests")
            .description("Requests served under an ADR-0406 admin legal elevation")
            .tag("access", it.name)
            .register(registry)
    }

    fun admitted(access: ElevationAccess) = counters.getValue(access).increment()
}
