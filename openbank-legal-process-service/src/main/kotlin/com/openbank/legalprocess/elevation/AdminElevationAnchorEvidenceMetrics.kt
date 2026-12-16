// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.elevation

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Boot-registered, bounded-label evidence metrics; no ID or payload ever becomes a label. */
@Startup
@ApplicationScoped
internal class AdminElevationAnchorEvidenceMetrics(registry: MeterRegistry) {
    private val pending = AtomicLong()
    private val oldestAge = AtomicLong()
    private val maxAttempts = AtomicLong()
    private val watermarkLag = AtomicLong(-1)
    private val lastCheck = AtomicReference(Double.NaN)
    private val outcomes = AdminElevationVerificationOutcome.entries.associateWith { AtomicInteger() }.toMutableMap()
    private val failures = registry.counter(DELIVERY_FAILURES)

    init {
        Gauge.builder(OUTBOX_PENDING, pending) { it.get().toDouble() }.strongReference(true).register(registry)
        Gauge.builder(OUTBOX_AGE, oldestAge) { it.get().toDouble() }.strongReference(true).register(registry)
        Gauge.builder(OUTBOX_MAX_ATTEMPTS, maxAttempts) { it.get().toDouble() }.strongReference(true).register(registry)
        Gauge.builder(WATERMARK_LAG, watermarkLag) { it.get().toDouble() }.strongReference(true).register(registry)
        Gauge.builder(LAST_CHECK, lastCheck) { it.get() }.strongReference(true).register(registry)
        outcomes.forEach { (outcome, value) ->
            Gauge.builder(VERIFICATION_STATUS, value) { it.get().toDouble() }
                .tag("outcome", outcome.name.lowercase())
                .strongReference(true)
                .register(registry)
        }
        outcomes.getValue(AdminElevationVerificationOutcome.UNAVAILABLE).set(1)
    }

    fun outbox(pendingRows: Long, oldestAgeSeconds: Long, maximumAttempts: Long) {
        pending.set(pendingRows)
        oldestAge.set(oldestAgeSeconds)
        maxAttempts.set(maximumAttempts)
    }

    fun deliveryFailed() = failures.increment()

    fun verification(outcome: AdminElevationVerificationOutcome, lagEntries: Long) {
        outcomes.forEach { (candidate, value) -> value.set(if (candidate == outcome) 1 else 0) }
        watermarkLag.set(lagEntries)
        lastCheck.set(Instant.now().toEpochMilli() / MILLIS_PER_SECOND)
    }

    companion object {
        const val OUTBOX_PENDING = "openbank.legal.admin.elevation.anchor.outbox.pending"
        const val OUTBOX_AGE = "openbank.legal.admin.elevation.anchor.outbox.oldest.age.seconds"
        const val OUTBOX_MAX_ATTEMPTS = "openbank.legal.admin.elevation.anchor.outbox.max.attempts"
        const val DELIVERY_FAILURES = "openbank.legal.admin.elevation.anchor.delivery.failures"
        const val WATERMARK_LAG = "openbank.legal.admin.elevation.anchor.watermark.lag.entries"
        const val VERIFICATION_STATUS = "openbank.legal.admin.elevation.anchor.verification.status"
        const val LAST_CHECK = "openbank.legal.admin.elevation.anchor.verification.last.check.timestamp.seconds"
        private const val MILLIS_PER_SECOND = 1_000.0
    }
}
