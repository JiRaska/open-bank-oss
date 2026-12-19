// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * Ingest freshness telemetry for DORA reporting (ADR-0023, F8). Reporting only: nothing here gates
 * readiness, and there is deliberately no `@Readiness` check over these values (#19268).
 *
 * The analytics layer is eventually consistent, which is acceptable for reporting only if the
 * *staleness is observable*. This bean records the age of the last ingested event (now - occurredAt),
 * the wall-clock time of the last successful ingest, and a running count of quarantined messages, and
 * exposes them as Micrometer gauges.
 *
 * What the lag gauge is NOT: a measure of how far behind the consumer is. It is the age of ONE event
 * and only changes when another event arrives, so a replayed or late event makes it huge on a sink
 * that is fully caught up, and a sink that stopped consuming keeps its last small value. Neither can
 * be told apart from a healthy sink by reading it, which is why no readiness check reads it.
 * A stalled sink is detected from the consumer-group lag (the `AnalyticsSinkConsumerBacklog` alert),
 * which is the broker's own measure of unconsumed records. Quarantined messages are alerted on by
 * `AnalyticsSinkQuarantinedRecords` (an increase of the dead-letter gauge).
 *
 * `@Startup`: ApplicationScoped is lazy, and this bean used to be created by the readiness check; with
 * that gone the gauges would not exist until the first message, so an alert on them could not tell
 * "not registered yet" from "gone". They are registered at 0 / -1 at boot.
 */
@Startup
@ApplicationScoped
class IngestFreshness {

    @Inject lateinit var registry: MeterRegistry

    @Inject lateinit var clock: Clock

    /** Age in seconds of the last ingested event (now - occurredAt); -1 until the first event is seen. */
    private val lagSeconds = AtomicLong(-1)

    /** Epoch millis of the last successful ingest; 0 until the first event. */
    private val lastIngestEpochMs = AtomicLong(0)

    /**
     * Messages quarantined to `dead_letter_events` (and acked, so never reaching the Kafka DLQ) by this
     * process since start. Never decreases within a process and resets on restart.
     */
    private val deadLetterCount = AtomicLong(0)

    @PostConstruct
    fun bindGauges() {
        Gauge.builder("openbank_analytics_ingest_lag_seconds", lagSeconds) { it.get().toDouble() }
            .description(
                "Age in seconds of the last ingested event (now - occurredAt); -1 before the first event. " +
                    "Not consumer lag.",
            )
            .register(registry)
        Gauge.builder("openbank_analytics_last_ingest_epoch_ms", lastIngestEpochMs) { it.get().toDouble() }
            .description("Wall-clock epoch millis of the last successful ingest; 0 before the first event.")
            .register(registry)
        Gauge.builder("openbank_analytics_dead_letter_total", deadLetterCount) { it.get().toDouble() }
            .description("Messages quarantined by this process since start; resets on restart.")
            .register(registry)
    }

    fun recordIngest(occurredAt: Instant) {
        val now = Instant.now(clock)
        lagSeconds.set((now.epochSecond - occurredAt.epochSecond).coerceAtLeast(0))
        lastIngestEpochMs.set(now.toEpochMilli())
    }

    fun recordDeadLetter() {
        deadLetterCount.incrementAndGet()
    }

    fun currentLagSeconds(): Long = lagSeconds.get()
    fun lastIngestEpochMs(): Long = lastIngestEpochMs.get()
    fun deadLetters(): Long = deadLetterCount.get()
}
