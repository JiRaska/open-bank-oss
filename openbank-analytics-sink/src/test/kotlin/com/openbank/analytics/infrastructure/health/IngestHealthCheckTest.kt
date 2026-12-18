// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.health

import com.openbank.analytics.application.IngestFreshness
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.health.HealthCheckResponse
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * Readiness must not depend on the age of an event (#19268).
 *
 * `IngestFreshness` records `now - occurredAt` of the LAST event, which is the age of one event and
 * not a backlog. A replayed or late event on a caught-up sink therefore used to take the only replica
 * out of readiness (`0/1`, recovered only by a restart), while a sink that had stopped consuming kept
 * its last small value and stayed Ready. These tests pin the first half; the second is covered by the
 * consumer-group-lag alert, held by the promtool test `analytics_sink_backlog_alerts_test.yaml`.
 */
class IngestHealthCheckTest {

    private val now = Instant.parse("2026-12-18T12:00:00Z")
    private val registry = SimpleMeterRegistry()
    private val freshness = IngestFreshness().also {
        it.registry = registry
        it.clock = Clock.fixed(now, ZoneOffset.UTC)
        it.bindGauges()
    }
    private val check = IngestHealthCheck().also { it.freshness = freshness }

    @Test
    fun `a fresh sink with no event yet is UP`() {
        assertThat(check.call().status).isEqualTo(HealthCheckResponse.Status.UP)
    }

    @Test
    fun `an event with an old occurredAt leaves readiness UP`() {
        // 15 days old, the order of the replayed dead letters that took the sandbox sink to 0/1.
        freshness.recordIngest(now.minus(Duration.ofDays(15)))

        val response = check.call()

        assertThat(freshness.currentLagSeconds()).isGreaterThan(1_000_000)
        assertThat(response.status).isEqualTo(HealthCheckResponse.Status.UP)
    }

    @Test
    fun `a large quarantine count leaves readiness UP`() {
        repeat(1_000) { freshness.recordDeadLetter() }

        assertThat(check.call().status).isEqualTo(HealthCheckResponse.Status.UP)
        assertThat(freshness.deadLetters()).isEqualTo(1_000)
    }

    @Test
    fun `the event-age gauge still reports the age of the last event`() {
        freshness.recordIngest(now.minusSeconds(42))

        assertThat(registry.get("openbank_analytics_ingest_lag_seconds").gauge().value()).isEqualTo(42.0)
        assertThat(registry.get("openbank_analytics_ingest_lag_seconds").gauge().id.description)
            .contains("last ingested event")
    }

    @Test
    fun `the readiness response reports the values as data`() {
        freshness.recordIngest(now.minusSeconds(7))

        val data = check.call().data.get()

        assertThat(data["lastEventAgeSeconds"]).isEqualTo(7L)
        assertThat(data["deadLetters"]).isEqualTo(0L)
        assertThat(data).doesNotContainKeys("lagSeconds", "maxLagSeconds", "maxDeadLetters")
    }
}
