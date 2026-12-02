// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * ISDS intake instruments. Tag values are closed enums plus the configured mailbox key — never a
 * message ID, subject or any other content.
 *
 * t=0 on a cold pod: counters exist at 0 (registered here eagerly for every kind, so an absent
 * series means "not instrumented", not "never failed"). The last-complete-run gauge is registered
 * only once a value is KNOWN — seeded from the database at startup, never from Instant.EPOCH — so a
 * mailbox that has never completed a run has no series rather than a decades-old one. The pending
 * age gauge is registered after the first measurement and reads 0 for an empty backlog.
 */
@Suppress("TooManyFunctions") // One small recorder per instrument.
class IsdsPollMetrics(private val registry: MeterRegistry?, private val mailbox: String) {
    private val lastComplete = AtomicReference<Instant?>(null)
    private val pendingAge = AtomicReference<Double?>(null)
    private val registered = ConcurrentHashMap.newKeySet<String>()

    init {
        IsdsFailureKind.entries.forEach { failureCounter(it) }
        listOf("POLL", "RECONCILE").forEach { kind ->
            RUN_OUTCOMES.forEach { runCounter(kind, it) }
        }
        counter(DISCOVERED)
        counter(IMPORTED)
        counter(DELIVERY_REFRESHED)
        listOf("MESSAGE", "DELIVERY_INFO").forEach { unverifiedCounter(it) }
    }

    fun run(kind: String, outcome: String) = runCounter(kind, outcome)?.increment()

    fun failure(kind: IsdsFailureKind) = failureCounter(kind)?.increment()

    fun discovered(count: Int) = counter(DISCOVERED)?.increment(count.toDouble())

    fun imported() = counter(IMPORTED)?.increment()

    fun deliveryRefreshed() = counter(DELIVERY_REFRESHED)?.increment()

    fun unverified(artifact: String) = unverifiedCounter(artifact)?.increment()

    fun completed(at: Instant) {
        lastComplete.set(at)
        registerOnce(LAST_COMPLETE) {
            Gauge.builder(LAST_COMPLETE, lastComplete) { ref -> ref.get()?.epochSecond?.toDouble() ?: Double.NaN }
                .tag("mailbox", mailbox).strongReference(true)
        }
    }

    fun pendingAge(seconds: Double) {
        pendingAge.set(seconds)
        registerOnce(PENDING_AGE) {
            Gauge.builder(PENDING_AGE, pendingAge) { ref -> ref.get() ?: Double.NaN }
                .tag("mailbox", mailbox).strongReference(true)
        }
    }

    internal fun lastCompleteValue(): Instant? = lastComplete.get()

    private fun registerOnce(name: String, builder: () -> Gauge.Builder<*>) {
        val r = registry ?: return
        if (registered.add(name)) builder().register(r)
    }

    private fun counter(name: String): Counter? =
        registry?.let { Counter.builder(name).tag("mailbox", mailbox).register(it) }

    private fun runCounter(kind: String, outcome: String): Counter? = registry?.let {
        Counter.builder(RUNS).tag("mailbox", mailbox).tag("kind", kind).tag("outcome", outcome).register(it)
    }

    private fun failureCounter(kind: IsdsFailureKind): Counter? = registry?.let {
        Counter.builder(FAILURES).tag("mailbox", mailbox).tag("kind", kind.name.lowercase()).register(it)
    }

    private fun unverifiedCounter(artifact: String): Counter? = registry?.let {
        Counter.builder(UNVERIFIED).tag("mailbox", mailbox).tag("artifact", artifact.lowercase()).register(it)
    }

    companion object {
        const val RUNS = "openbank.legal.isds.poll.runs"
        const val FAILURES = "openbank.legal.isds.poll.failures"
        const val DISCOVERED = "openbank.legal.isds.messages.discovered"
        const val IMPORTED = "openbank.legal.isds.messages.imported"
        const val DELIVERY_REFRESHED = "openbank.legal.isds.delivery.info.refreshed"
        const val UNVERIFIED = "openbank.legal.isds.signature.unverified"
        const val LAST_COMPLETE = "openbank.legal.isds.poll.last.complete.run.timestamp.seconds"
        const val PENDING_AGE = "openbank.legal.isds.pending.oldest.age.seconds"
        val RUN_OUTCOMES = listOf("COMPLETE", "INCOMPLETE", "DISCOVERY_FAILED", "INTERRUPTED", "SKIPPED_LEASE_HELD")
    }
}
