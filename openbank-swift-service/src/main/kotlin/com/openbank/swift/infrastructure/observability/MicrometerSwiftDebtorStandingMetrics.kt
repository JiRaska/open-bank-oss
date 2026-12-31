// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.observability

import com.openbank.swift.application.port.out.DebtorStandingOutcome
import com.openbank.swift.application.port.out.SwiftDebtorStandingMetrics
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject

/** Every series exists at zero from startup, so an alert can tell "none" from "not measured". */
@Startup
@ApplicationScoped
class MicrometerSwiftDebtorStandingMetrics : SwiftDebtorStandingMetrics {
    @Inject
    lateinit var registryInstance: Instance<MeterRegistry>

    private var counters: Map<DebtorStandingOutcome, Counter> = emptyMap()

    @PostConstruct
    fun register() {
        if (registryInstance.isResolvable) bindTo(registryInstance.get())
    }

    fun bindTo(registry: MeterRegistry) {
        counters = DebtorStandingOutcome.entries.associateWith { registry.counter(METRIC, "outcome", it.label) }
    }

    override fun record(outcome: DebtorStandingOutcome) {
        counters[outcome]?.increment()
    }

    companion object {
        const val METRIC = "openbank_swift_debtor_standing_total"
    }
}
