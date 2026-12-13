// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Reply instruments. Tags are closed enums only — never a reply id, recipient, basis or subject
 * (a per-basis tag would reveal that a criminal or FIU request exists: tipping-off).
 *
 * t=0 on a cold pod: counters exist at 0 from registration. The SLA gauges are registered only
 * after the first MEASUREMENT from the database (done at startup), and read 0 for an empty
 * queue — never seeded from Instant.EPOCH, so no "decades overdue" reading on boot.
 */
class ReplyMetrics(private val registry: MeterRegistry?) {
    private val gauges = ConcurrentHashMap<String, AtomicReference<Double>>()
    private val terminalCounter: Counter? = registry?.let { Counter.builder(SEND_FAILED_TOTAL).register(it) }

    init {
        SEND_OUTCOMES.forEach { sendCounter(it) }
        FAILURE_KINDS.forEach { failureCounter(it) }
    }

    fun sent(outcome: String) = sendCounter(outcome)?.increment()

    fun failure(kind: String) = failureCounter(kind)?.increment()

    /** A reply settled as SEND_FAILED: its own counter, never an outcome of [SENT]. */
    fun sendFailed() = terminalCounter?.increment()

    /** Measured SLA state of open replies and the outbox. */
    fun measured(
        overdue: Long,
        oldestOverdueSeconds: Double,
        oldestPendingSendSeconds: Double,
        oldestMissingSignedCopySeconds: Double,
    ) {
        gauge(MISSING_SIGNED_COPY_AGE, oldestMissingSignedCopySeconds)
        gauge(OVERDUE, overdue.toDouble())
        gauge(OLDEST_OVERDUE_AGE, oldestOverdueSeconds)
        gauge(OUTBOX_OLDEST_AGE, oldestPendingSendSeconds)
    }

    /** Open replies not yet overdue but due within the at-risk window (statutory deadline at risk). */
    fun atRisk(count: Long) = gauge(AT_RISK, count.toDouble())

    /** Replies currently SEND_FAILED (not requeued, not superseded); measured, 0 when none. */
    fun sendFailedNow(count: Long) = gauge(SEND_FAILED_CURRENT, count.toDouble())

    internal fun value(name: String): Double? = gauges[name]?.get()

    private fun gauge(name: String, value: Double) {
        val holder = gauges.computeIfAbsent(name) { key ->
            AtomicReference(value).also { ref ->
                registry?.let { Gauge.builder(key, ref) { it.get() }.strongReference(true).register(it) }
            }
        }
        holder.set(value)
    }

    private fun sendCounter(outcome: String): Counter? =
        registry?.let { Counter.builder(SENT).tag("outcome", outcome).register(it) }

    private fun failureCounter(kind: String): Counter? =
        registry?.let { Counter.builder(FAILURES).tag("kind", kind.lowercase()).register(it) }

    companion object {
        const val SENT = "openbank.legal.reply.sent"
        const val FAILURES = "openbank.legal.reply.send.failures"
        const val OVERDUE = "openbank.legal.reply.overdue"
        const val AT_RISK = "openbank.legal.reply.deadline.at.risk"
        const val OLDEST_OVERDUE_AGE = "openbank.legal.reply.oldest.overdue.age.seconds"

        /** Age of the oldest SENT reply still without a verified signed copy; 0 when none. */
        const val MISSING_SIGNED_COPY_AGE = "openbank.legal.reply.signed.copy.missing.oldest.age.seconds"

        /** Replies settled SEND_FAILED (counter) and currently SEND_FAILED (gauge), #18747. */
        const val SEND_FAILED_TOTAL = "openbank.legal.reply.send.failed.terminal"
        const val SEND_FAILED_CURRENT = "openbank.legal.reply.send.failed.current"
        const val OUTBOX_OLDEST_AGE = "openbank.legal.reply.outbox.oldest.pending.age.seconds"

        /** accepted: ISDS returned a dmID; recovered: a lost outcome was found by reconciliation; duplicate: two dmIDs. */
        val SEND_OUTCOMES = listOf("accepted", "recovered", "duplicate", "lease_lost")
        val FAILURE_KINDS =
            listOf("AUTH", "TRANSPORT", "PROTOCOL", "STORAGE", "SATURATED", "LEASE_LOST", "EVIDENCE", "INTERNAL")
    }
}
