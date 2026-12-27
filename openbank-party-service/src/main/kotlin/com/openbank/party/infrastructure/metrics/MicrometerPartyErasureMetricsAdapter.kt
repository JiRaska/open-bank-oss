// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.metrics

import com.openbank.party.application.port.out.PartyErasureMetricsPort
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * `openbank.party.erasure.missing{service}` and `openbank.party.erasure.pending.decision{service}`.
 * A series appears with the first measurement, never at 0 on a cold pod.
 */
@ApplicationScoped
class MicrometerPartyErasureMetricsAdapter(private val registryInstance: Instance<MeterRegistry>) :
    PartyErasureMetricsPort {
    private val values = ConcurrentHashMap<Pair<String, String>, AtomicLong>()

    override fun measured(services: Set<String>, missing: Map<String, Long>, pendingDecision: Map<String, Long>) {
        publish(MISSING, services, missing)
        publish(PENDING, services, pendingDecision)
    }

    /** A service that dropped out of [counts] goes back to 0; its last value must not linger. */
    private fun publish(name: String, services: Set<String>, counts: Map<String, Long>) {
        val known = values.keys.filter { it.first == name }.map { it.second }
        (services + counts.keys + known).forEach { service ->
            values.computeIfAbsent(name to service) { AtomicLong().also { register(name, service, it) } }
                .set(counts[service] ?: 0)
        }
    }

    private fun register(name: String, service: String, value: AtomicLong) {
        if (registryInstance.isResolvable) {
            Gauge.builder(name, value) { it.toDouble() }.tag("service", service).register(registryInstance.get())
        }
    }

    private companion object {
        const val MISSING = "openbank.party.erasure.missing"
        const val PENDING = "openbank.party.erasure.pending.decision"
    }
}
