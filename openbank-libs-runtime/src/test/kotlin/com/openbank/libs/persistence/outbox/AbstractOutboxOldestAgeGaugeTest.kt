// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.persistence.outbox

import com.openbank.libs.observability.DomainMetrics
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/**
 * Unit tests for [AbstractOutboxOldestAgeGauge] (ADR-0327 D10), mirroring the sibling
 * Backlog/DeadLetter gauge suites. The load-bearing property — what a cold pod reports before any
 * refresh — is asserted against the registered supplier, exactly as a Prometheus scrape would see
 * it: 0 at t = 0, the repository's age after a refresh, and 0 (never a sentinel) when nothing is
 * eligible.
 */
class AbstractOutboxOldestAgeGaugeTest {

    private class TestGauge(
        override val service: String,
        private val repo: OutboxRepositoryV2,
        metrics: DomainMetrics,
    ) : AbstractOutboxOldestAgeGauge(metrics) {
        override val repository: OutboxRepositoryV2 get() = repo
        fun register() = registerOldestAgeGauge()
        suspend fun refresh(now: Instant) = refreshOldestAge(now)
    }

    @Test
    fun `registerOldestAgeGauge registers exactly one gauge under this gauge's own service tag`() {
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val gauge = TestGauge("ledger", mockk(), metrics)

        gauge.register()

        verify(exactly = 1) { metrics.registerOutboxOldestAge("ledger", any()) }
    }

    @Test
    fun `the gauge reads 0 before any refresh, then the age the repository last reported`() {
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val supplier = slot<() -> Number>()
        every { metrics.registerOutboxOldestAge("ledger", capture(supplier)) } returns Unit
        val repo = mockk<OutboxRepositoryV2>()
        val now = Instant.parse("2026-10-14T12:00:00Z")
        coEvery { repo.oldestProcessableAge(now) } returns Duration.ofSeconds(42)
        val gauge = TestGauge("ledger", repo, metrics)
        gauge.register()

        assertThat(supplier.captured().toLong()).isEqualTo(0L)
        // A cold read must not hit the repository at all — the supplier must serve the cached
        // zero, not query per scrape.
        coVerify(exactly = 0) { repo.oldestProcessableAge(any()) }

        runBlocking { gauge.refresh(now) }

        // Falsifying assertion: a mutant that drops the AtomicLong::set call, negates the
        // refresh conditional, or replaces refreshOldestAge's return leaves the gauge at 0.
        assertThat(supplier.captured().toLong()).isEqualTo(42L)
        assertThat(gauge.currentAgeSeconds()).isEqualTo(42L)
    }

    @Test
    fun `a null age from the repository is reported as 0, never a timestamp sentinel`() {
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val supplier = slot<() -> Number>()
        every { metrics.registerOutboxOldestAge("ledger", capture(supplier)) } returns Unit
        val repo = mockk<OutboxRepositoryV2>()
        val now = Instant.parse("2026-10-14T12:00:00Z")
        coEvery { repo.oldestProcessableAge(now) } returns null
        val gauge = TestGauge("ledger", repo, metrics)
        gauge.register()

        runBlocking { gauge.refresh(now) }

        // "nothing eligible" must render as 0 on the scrape, or OutboxOldestRowStale fires on an
        // empty table — the ADR-0237 epoch-sentinel failure this gauge was built to avoid.
        assertThat(supplier.captured().toLong()).isEqualTo(0L)
    }

    @Test
    fun `a failing refresh does not throw, keeps the last good value and counts the failure`() {
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val repo = mockk<OutboxRepositoryV2>()
        val now = Instant.parse("2026-10-14T12:00:00Z")
        coEvery { repo.oldestProcessableAge(now) } returns Duration.ofSeconds(42) andThenThrows
            java.net.ConnectException("Connection refused")
        val gauge = TestGauge("ledger", repo, metrics)

        runBlocking { gauge.refresh(now) }
        runBlocking { gauge.refresh(now) }

        assertThat(gauge.currentAgeSeconds()).isEqualTo(42L)
        verify(exactly = 1) { metrics.outboxGaugeRefreshFailed("ledger", "oldest_age") }
    }

    @Test
    fun `cancellation is not swallowed`() {
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val repo = mockk<OutboxRepositoryV2>()
        coEvery { repo.oldestProcessableAge(any()) } throws kotlinx.coroutines.CancellationException("stop")
        val gauge = TestGauge("ledger", repo, metrics)

        assertThatThrownBy { runBlocking { gauge.refresh(Instant.now()) } }
            .isInstanceOf(java.util.concurrent.CancellationException::class.java)
        verify(exactly = 0) { metrics.outboxGaugeRefreshFailed(any(), any()) }
    }

    // A real reactive read suspends, so its result or failure arrives on resume, not from the call.
    @Test
    fun `a suspended read is waited for before the gauge changes`(): Unit = runBlocking {
        val answer = CompletableDeferred<Duration?>()
        val repo = mockk<OutboxRepositoryV2>()
        coEvery { repo.oldestProcessableAge(any()) } coAnswers { answer.await() }
        val gauge = TestGauge("ledger", repo, mockk(relaxed = true))

        val refresh = async(start = CoroutineStart.UNDISPATCHED) { gauge.refresh(Instant.now()) }
        assertThat(refresh.isCompleted).isFalse()
        assertThat(gauge.currentAgeSeconds()).isZero()
        answer.complete(Duration.ofSeconds(42))
        refresh.await()

        assertThat(gauge.currentAgeSeconds()).isEqualTo(42L)
    }

    @Test
    fun `a read cancelled while suspended stays a cancellation and is not counted as a failure`(): Unit = runBlocking {
        supervisorScope {
            val answer = CompletableDeferred<Duration?>()
            val metrics = mockk<DomainMetrics>(relaxed = true)
            val repo = mockk<OutboxRepositoryV2>()
            coEvery { repo.oldestProcessableAge(any()) } coAnswers { answer.await() }
            val gauge = TestGauge("ledger", repo, metrics)

            val refresh = async(start = CoroutineStart.UNDISPATCHED) { gauge.refresh(Instant.now()) }
            answer.completeExceptionally(kotlinx.coroutines.CancellationException("shutdown"))

            assertThat(runCatching { refresh.await() }.exceptionOrNull()).hasMessage("shutdown")
            verify(exactly = 0) { metrics.outboxGaugeRefreshFailed(any(), any()) }
        }
    }
}
