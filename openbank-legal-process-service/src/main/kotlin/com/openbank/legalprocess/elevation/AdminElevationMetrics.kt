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

    /**
     * `openbank_legal_admin_elevation_restricted_requests_total`: requests admitted under an APPROVED
     * restricted (tipping-off) scope, ADR-0406 D7. No tags at all, so nothing about the case or the
     * person can reach a label, an alert or a page.
     */
    private val restricted: Counter = Counter.builder("openbank.legal.admin.elevation.restricted.requests")
        .description("Requests served under an ADR-0406 restricted (tipping-off) admin elevation")
        .register(registry)

    fun admitted(access: ElevationAccess) = counters.getValue(access).increment()

    fun restrictedAdmitted() = restricted.increment()
}
