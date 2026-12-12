// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Court-notification instruments. Closed tags only — never a court, debtor or account.
 *
 * t=0 on a cold pod: the consumed/escalated counters exist at 0 from registration; the SLA gauges
 * are registered by the first MEASUREMENT from the database (done at startup by
 * [CourtNotificationScheduler]) and read 0 for an empty backlog, never seeded from EPOCH.
 */
@ApplicationScoped
internal class CourtNotificationMetrics(registry: Instance<MeterRegistry>) {
    private val registry: MeterRegistry? = if (registry.isResolvable) registry.get() else null
    private val gauges = ConcurrentHashMap<String, AtomicReference<Double>>()

    init {
        OUTCOMES.forEach { counter(it) }
        this.registry?.let { Counter.builder(ESCALATED).register(it) }
    }

    fun consumed(outcome: String) = counter(outcome)?.increment()

    fun escalated(count: Int) = registry?.let { Counter.builder(ESCALATED).register(it).increment(count.toDouble()) }

    fun measured(sla: CourtNotificationSla) {
        gauge(OPEN, sla.open.toDouble())
        gauge(OVERDUE, sla.overdue.toDouble())
        gauge(OLDEST_OVERDUE_AGE, sla.oldestOverdueSeconds)
        gauge(UNMATCHED, sla.unmatched.toDouble())
    }

    internal fun value(name: String): Double? = gauges[name]?.get()

    private fun counter(outcome: String): Counter? =
        registry?.let { Counter.builder(CONSUMED).tag("outcome", outcome).register(it) }

    private fun gauge(name: String, value: Double) {
        gauges.computeIfAbsent(name) { key ->
            AtomicReference(value).also { ref ->
                registry?.let { Gauge.builder(key, ref) { it.get() }.strongReference(true).register(it) }
            }
        }.set(value)
    }

    companion object {
        const val CONSUMED = "openbank.legal.court.notification.events"
        const val ESCALATED = "openbank.legal.court.notification.escalated"
        const val OPEN = "openbank.legal.court.notification.open"
        const val OVERDUE = "openbank.legal.court.notification.overdue"

        /** Open "courts unknown" duties awaiting manual resolution or a later attested notice. */
        const val UNMATCHED = "openbank.legal.court.notification.unmatched"
        const val OLDEST_OVERDUE_AGE = "openbank.legal.court.notification.oldest.overdue.age.seconds"
        val OUTCOMES = listOf("recorded", "duplicate", "synthetic", "unmatched", "malformed")
    }
}
