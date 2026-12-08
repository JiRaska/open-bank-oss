// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.ratelimit

import com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class McpRateLimiterTest {

    private val start = Instant.parse("2026-07-26T10:00:00Z")

    private fun limiterAt(now: Instant) = McpRateLimiter.withDefaults().apply {
        clock = Clock.fixed(now, ZoneOffset.UTC)
    }

    @Test
    fun `the window is per acting agent, not global`() {
        val limiter = limiterAt(start)
        limiter.callsPerMinute = 1

        assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
        assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.THROTTLED_BURST)
        // A second agent must be untouched by the first one's burst.
        assertThat(limiter.check("agent:b")).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
    }

    @Test
    fun `the burst window reopens in the next minute`() {
        val limiter = limiterAt(start)
        limiter.callsPerMinute = 1
        limiter.check("agent:a")
        assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.THROTTLED_BURST)

        limiter.clock = Clock.fixed(start.plus(Duration.ofMinutes(1)), ZoneOffset.UTC)

        assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
    }

    @Test
    fun `the daily budget survives the burst window reopening`() {
        val limiter = limiterAt(start)
        limiter.callsPerMinute = 1000
        limiter.callsPerDay = 3

        repeat(3) { assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.ALLOWED) }
        limiter.clock = Clock.fixed(start.plus(Duration.ofMinutes(5)), ZoneOffset.UTC)

        assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.THROTTLED_DAILY)
    }

    @Test
    fun `disabling the limiter is an explicit config choice, not the default`() {
        assertThat(McpRateLimiter.withDefaults().enabled).isTrue()

        val limiter = limiterAt(start)
        limiter.enabled = false
        limiter.callsPerMinute = 1
        repeat(5) { assertThat(limiter.check("agent:a")).isEqualTo(McpRateLimiter.Outcome.ALLOWED) }
    }

    @Test
    fun `the anonymous bucket is shared and separate from caller windows`() {
        val limiter = limiterAt(start)
        limiter.anonymousCallsPerMinute = 2

        assertThat(limiter.checkAnonymous()).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
        assertThat(limiter.checkAnonymous()).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
        assertThat(limiter.checkAnonymous()).isEqualTo(McpRateLimiter.Outcome.THROTTLED_BURST)
        // A caller literally named "anonymous" is a different key and keeps its own window.
        assertThat(limiter.check("anonymous")).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
    }

    @Test
    fun `the in-flight cap is per caller and frees on release`() {
        val limiter = limiterAt(start)
        limiter.maxInFlight = 2

        val first = limiter.acquire("agent:a").slot
        assertThat(first).isNotNull()
        assertThat(limiter.acquire("agent:a").slot).isNotNull()
        assertThat(limiter.acquire("agent:a").slot).isNull()
        assertThat(limiter.acquire("agent:b").slot).isNotNull()

        limiter.release(checkNotNull(first))
        assertThat(limiter.acquire("agent:a").slot).isNotNull()
    }

    @Test
    fun `a refused in-flight attempt does not leak a slot`() {
        val limiter = limiterAt(start)
        limiter.maxInFlight = 1
        val held = checkNotNull(limiter.acquire("agent:a").slot)
        repeat(5) { assertThat(limiter.acquire("agent:a").slot).isNull() }

        limiter.release(held)

        assertThat(limiter.acquire("agent:a").slot).isNotNull()
    }

    @Test
    fun `refusal-only traffic cannot grow the counter map without bound`() {
        val start = Instant.parse("2026-11-18T10:00:00Z")
        val limiter = limiterAt(start)
        repeat(12_000) { limiter.shouldAuditThrottle("refused-only-$it") }
        assertThat(limiter.trackedWindows).isEqualTo(12_000)
        // Two minutes later every one of those windows has closed; the next audit-window check prunes them.
        limiter.clock = Clock.fixed(start.plus(Duration.ofMinutes(2)), ZoneOffset.UTC)
        limiter.shouldAuditThrottle("after")
        assertThat(limiter.trackedWindows).isEqualTo(1)
    }

    @Test
    fun `a flood over the tracked-window cap triggers at most one full prune per minute`() {
        val limiter = limiterAt(Instant.parse("2026-11-18T10:00:30Z"))
        repeat(12_000) { limiter.shouldAuditThrottle("same-minute-$it") }
        assertThat(limiter.pruneRunCount).isEqualTo(1)
    }

    @Test
    fun `a shared bucket has no daily budget`() {
        val limiter = limiterAt(Instant.parse("2026-11-18T10:00:00Z")).apply { sharedCallsPerMinute = 5_000 }
        val outcomes = (1..1_001).map { limiter.checkShared("client-x") }
        assertThat(outcomes.last()).isEqualTo(McpRateLimiter.Outcome.ALLOWED)
    }
}
