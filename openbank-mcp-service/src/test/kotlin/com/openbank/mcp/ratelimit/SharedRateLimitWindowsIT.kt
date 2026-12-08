// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.ratelimit

import com.openbank.mcp.DockerRequirement
import com.openbank.mcp.infrastructure.customer.ValkeyKeyHasher
import com.openbank.mcp.infrastructure.ratelimit.InFlightSlots
import com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter
import com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter.Outcome
import com.openbank.mcp.infrastructure.ratelimit.RateLimitStoreUnavailableException
import com.openbank.mcp.infrastructure.ratelimit.SharedRateLimitWindows
import com.openbank.mcp.infrastructure.ratelimit.ValkeyRateLimitWindows
import io.quarkus.redis.runtime.datasource.ReactiveRedisDataSourceImpl
import io.vertx.mutiny.core.Vertx
import io.vertx.mutiny.redis.client.Redis
import io.vertx.mutiny.redis.client.RedisAPI
import io.vertx.redis.client.RedisOptions
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration

/**
 * McpRateLimiter on the SHARED store: two "pods" are two limiters with their own Redis clients
 * against one Valkey. The configured limits must hold for their SUM, which is what makes an HPA safe.
 *
 * Guard-removal proofs (PR evidence): per-pod counters make the per-minute and in-flight tests red;
 * a whole-counter TTL refreshed on every acquire (the first design) makes the leaked-slot test red;
 * generating the token after the call, or skipping the release on the failure path, makes the
 * lost-reply test red; no renewal makes the long-call test red.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedRateLimitWindowsIT {

    private val valkey: GenericContainer<*> = GenericContainer(DockerImageName.parse("valkey/valkey:9.1.3-alpine"))
        .withExposedPorts(6379)
    private val vertx = Vertx.vertx()
    private val clients = mutableListOf<Redis>()

    @BeforeAll
    fun start() {
        DockerRequirement.require("SharedRateLimitWindowsIT")
        valkey.start()
    }

    @AfterAll
    fun close() {
        clients.forEach { it.close() }
        vertx.closeAndAwait()
        if (valkey.isRunning) valkey.stop()
    }

    private fun windows(
        url: String = "redis://${valkey.host}:${valkey.firstMappedPort}",
        clock: () -> Long = System::nanoTime,
    ): ValkeyRateLimitWindows {
        val client = Redis.createClient(vertx, RedisOptions().setConnectionString(url))
        clients += client
        val ds = ReactiveRedisDataSourceImpl(vertx, client, RedisAPI.api(client))
        return ValkeyRateLimitWindows(ds, TIMEOUT, HASHER, clock)
    }

    private fun pod(store: SharedRateLimitWindows = windows(), leaseMs: Long = LEASE_MS) = McpRateLimiter(
        enabled = true,
        callsPerMinute = PER_MINUTE,
        callsPerDay = 1000,
        anonymousCallsPerMinute = 10,
        maxInFlight = IN_FLIGHT,
        inFlightLeaseMs = leaseMs,
    ).also { it.shared = store }

    /** The server applies the acquire, then the reply is "lost" (a client-side timeout). */
    private class LostReply(private val real: SharedRateLimitWindows) : SharedRateLimitWindows by real {
        override fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean {
            real.acquire(key, token, max, leaseMs)
            throw RateLimitStoreUnavailableException("simulated: reply lost after the server acquired")
        }
    }

    /** The first renewal throws an Error (not a RuntimeException), so only the tick's outer catch sees it. */
    private class ErrorOnceRenew(private val real: SharedRateLimitWindows) : SharedRateLimitWindows by real {
        private val thrown = java.util.concurrent.atomic.AtomicBoolean(false)

        override fun renewAll(held: List<Pair<String, String>>, leaseMs: Long) {
            if (thrown.compareAndSet(false, true)) throw AssertionError("simulated Error in the renewal stage")
            real.renewAll(held, leaseMs)
        }
    }

    /** Every release throws a non-store RuntimeException (e.g. a hasher failure). */
    private class ThrowingRelease(private val real: SharedRateLimitWindows) : SharedRateLimitWindows by real {
        override fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean {
            if (key.endsWith("agent:boom")) throw RateLimitStoreUnavailableException("simulated acquire failure")
            return real.acquire(key, token, max, leaseMs)
        }

        override fun release(key: String, token: String): Unit = error("simulated hasher failure")

        override fun releaseAll(held: List<Pair<String, String>>): Unit = error("simulated hasher failure")
    }

    @BeforeEach
    fun flush() {
        val url = "redis://${valkey.host}:${valkey.firstMappedPort}"
        val c = Redis.createClient(vertx, RedisOptions().setConnectionString(url))
        clients += c
        RedisAPI.api(c).flushallAndAwait(emptyList())
    }

    @Test
    fun `the per-minute limit holds for the sum of two pods`() {
        val a = pod()
        val b = pod()
        val outcomes = (1..PER_MINUTE * 2).map { i -> (if (i % 2 == 0) a else b).check("agent:x") }
        assertThat(outcomes.count { it == Outcome.ALLOWED }).isEqualTo(PER_MINUTE)
        assertThat(outcomes.count { it == Outcome.THROTTLED_BURST }).isEqualTo(PER_MINUTE)
    }

    @Test
    fun `in-flight slots are shared and returned`() {
        val a = pod()
        val b = pod()
        val first = checkNotNull(a.acquire("agent:y").slot)
        val second = checkNotNull(b.acquire("agent:y").slot)
        assertThat(a.acquire("agent:y").slot).`as`("cap %d reached across pods", IN_FLIGHT).isNull()
        b.release(second)
        val third = checkNotNull(a.acquire("agent:y").slot)
        a.release(first)
        a.release(third)
    }

    @Test
    fun `a slot whose holder died frees after its lease, even while the key stays busy`() {
        val dead = pod()
        // Two slots taken, then the pod "crashes": no release, and its renewals stop.
        repeat(IN_FLIGHT) { dead.slots.abandon(checkNotNull(dead.acquire("agent:leak").slot)) }
        val live = pod()
        val started = System.nanoTime()
        var admitted: InFlightSlots.Slot? = null
        // Steady traffic on the same key the whole time: under a whole-counter TTL this never frees.
        while (admitted == null && elapsedMs(started) < LEASE_MS * 3) {
            admitted = live.acquire("agent:leak").slot
            if (admitted == null) Thread.sleep(POLL_MS)
        }
        assertThat(admitted).`as`("a leaked slot must free after its lease").isNotNull()
        assertThat(elapsedMs(started)).isGreaterThanOrEqualTo(LEASE_MS - POLL_MS * 2)
        live.release(checkNotNull(admitted))
    }

    @Test
    fun `a held slot is renewed while its call runs and does not lapse`() {
        val holder = pod()
        val slots = (1..IN_FLIGHT).map { checkNotNull(holder.acquire("agent:long").slot) }
        Thread.sleep(LEASE_MS + LEASE_MS / 2)
        assertThat(pod().acquire("agent:long").slot).`as`("renewed leases still hold the cap").isNull()
        slots.forEach { holder.release(it) }
        assertThat(pod().acquire("agent:long").slot).isNotNull()
    }

    @Test
    fun `a reply lost after the server acquired does not leak the slot`() {
        val real = windows()
        val flaky = pod(LostReply(real))
        repeat(IN_FLIGHT * 2) {
            assertThat(flaky.acquire("agent:lost").slot).`as`("a lost reply is a refusal").isNull()
        }
        // Every server-side acquire is returned by token (asynchronously, off the request path), so
        // the full cap frees within a short bound and stays free.
        val healthy = pod(real)
        val started = System.nanoTime()
        var slots = emptyList<InFlightSlots.Slot?>()
        while (elapsedMs(started) < LEASE_MS * 2 / 3) {
            slots = (1..IN_FLIGHT).map { healthy.acquire("agent:lost").slot }
            if (slots.all { it != null }) break
            slots.filterNotNull().forEach { healthy.release(it) }
            Thread.sleep(POLL_MS)
        }
        assertThat(slots).`as`("returned before the lease could free them").doesNotContainNull()
        slots.forEach { healthy.release(checkNotNull(it)) }
    }

    @Test
    fun `windows are indexed by the store's clock - pods 30 minutes apart still share one budget`() {
        val ahead = java.time.Clock.offset(java.time.Clock.systemUTC(), java.time.Duration.ofMinutes(30))
        val a = pod().also { it.clock = ahead }
        val b = pod()
        val outcomes = (1..PER_MINUTE * 2).map { i -> (if (i % 2 == 0) a else b).check("agent:skew") }
        assertThat(outcomes.count { it == Outcome.ALLOWED })
            .`as`("a pod-clock window index would give each pod its own minute")
            .isEqualTo(PER_MINUTE)
    }

    @Test
    fun `many held slots are renewed in one batched round trip per tick and none lapses`() {
        val many = 150
        val holder = pod().also { it.maxInFlight = many }
        val slots = (1..many).map { checkNotNull(holder.acquire("agent:many").slot) }
        Thread.sleep(LEASE_MS * 2)
        val other = pod().also { it.maxInFlight = many }
        assertThat(other.acquire("agent:many").slot).`as`("all %d leases still held", many).isNull()
        slots.forEach { holder.release(it) }
    }

    @Test
    fun `a brownout opens the breaker - exactly 3 calls wait, one half-open probe, re-open, then close`() {
        val slow = GenericContainer(DockerImageName.parse("valkey/valkey:9.1.3-alpine")).withExposedPorts(6379)
        slow.start()
        val docker = DockerClientFactory.instance().client()
        // A monotonic test clock the test advances past the open window instead of sleeping 5 s.
        val now = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
        val openNs = ValkeyRateLimitWindows.BREAKER_OPEN_MS * 1_000_000L + 1
        try {
            val limiter = pod(windows("redis://${slow.host}:${slow.firstMappedPort}") { now.get() })
            assertThat(limiter.check("agent:warm")).isEqualTo(Outcome.ALLOWED)
            docker.pauseContainerCmd(slow.containerId).exec()
            try {
                // Closed -> open: exactly the first 3 calls wait for the timeout, the rest are refused fast.
                val first = (1..10).map { timed { limiter.check("agent:b") } }
                assertThat(first.map { it.first }).containsOnly(Outcome.UNAVAILABLE)
                assertThat(first.count { it.second >= SLOW_MS }).`as`("calls that waited").isEqualTo(3)
                assertThat(first.take(3).all { it.second >= SLOW_MS }).isTrue()
                println("brownout: ms=${first.map { it.second }}")

                // Half-open: past the window, of 4 concurrent callers exactly ONE probes the store.
                now.addAndGet(openNs)
                val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
                val probes = (1..4).map { pool.submit<Pair<Outcome, Long>> { timed { limiter.check("agent:b") } } }
                    .map { it.get() }
                pool.shutdown()
                assertThat(probes.map { it.first }).containsOnly(Outcome.UNAVAILABLE)
                assertThat(probes.count { it.second >= SLOW_MS }).`as`("half-open probes").isEqualTo(1)

                // The failed probe re-opened the breaker: refused fast again. The probe's own CAS owns this
                // (it pushed the window out before probing); the failure path never re-sets an open breaker.
                val reopened = (1..5).map { timed { limiter.check("agent:b") } }
                assertThat(reopened.maxOf { it.second }).isLessThan(SLOW_MS)
            } finally {
                docker.unpauseContainerCmd(slow.containerId).exec()
            }
            // Store back: past the window, a probe succeeds and closes the breaker. The client may need
            // a moment to drain the commands queued while paused, so a failed probe just re-opens it.
            var closed = Outcome.UNAVAILABLE
            repeat(RECOVERY_ATTEMPTS) {
                if (closed != Outcome.ALLOWED) {
                    now.addAndGet(openNs)
                    closed = limiter.check("agent:c")
                    if (closed != Outcome.ALLOWED) Thread.sleep(POLL_MS)
                }
            }
            assertThat(closed).`as`("a successful probe closes the breaker").isEqualTo(Outcome.ALLOWED)
            // Closed: a fresh key's whole minute budget is served normally (a fresh key, so no INCR queued
            // during the pause can land late in this window).
            assertThat((1..PER_MINUTE).map { limiter.check("agent:d") }).containsOnly(Outcome.ALLOWED)
        } finally {
            slow.stop()
        }
    }

    @Test
    fun `a slot held past the max hold is released even though its call never ended`() {
        val store = windows()
        val holder = pod(store).also { it.inFlightMaxHoldMs = MAX_HOLD_MS }
        val probe = pod(store)
        val acquiredAt = System.nanoTime()
        repeat(IN_FLIGHT) { checkNotNull(holder.acquire("agent:stuck").slot) } // never released
        // Still inside the max hold: held and renewed, so the cap is full.
        Thread.sleep(LEASE_MS / 2)
        assertThat(probe.acquire("agent:stuck").slot).isNull()
        var freed: InFlightSlots.Slot? = null
        while (freed == null && elapsedMs(acquiredAt) < MAX_HOLD_MS + LEASE_MS * 3) {
            freed = probe.acquire("agent:stuck").slot
            if (freed == null) Thread.sleep(POLL_MS)
        }
        assertThat(freed).`as`("a stuck call must not pin the cap past the max hold").isNotNull()
        // Never before the max hold: the renewer kept the slots until then.
        assertThat(elapsedMs(acquiredAt)).isGreaterThanOrEqualTo(MAX_HOLD_MS)
    }

    @Test
    fun `a renewal tick whose release throws keeps renewing every other held slot`() {
        val real = windows()
        val holder = pod(ThrowingRelease(real))
        // A failed acquire queues its release for the next tick; that release throws a RuntimeException.
        assertThat(holder.acquire("agent:boom").storeUnavailable).isTrue()
        val kept = (1..IN_FLIGHT).map { checkNotNull(holder.acquire("agent:keep").slot) }
        // Two leases later the kept slots must still be held: the throwing release did not stop the renewer.
        Thread.sleep(LEASE_MS * 2)
        assertThat(pod(real).acquire("agent:keep").slot).`as`("renewals continue after a throwing release").isNull()
        kept.forEach { holder.slots.abandon(it) }
    }

    @Test
    fun `releases never count toward the breaker - it opens after exactly 3 failed acquires`() {
        val slow = GenericContainer(DockerImageName.parse("valkey/valkey:9.1.3-alpine")).withExposedPorts(6379)
        slow.start()
        val docker = DockerClientFactory.instance().client()
        try {
            // A long lease: no renewal tick (a counted call) runs during the test.
            val limiter = pod(windows("redis://${slow.host}:${slow.firstMappedPort}"), leaseMs = LONG_LEASE_MS)
            val slots = (1..IN_FLIGHT).map { checkNotNull(limiter.acquire("agent:r").slot) }
            docker.pauseContainerCmd(slow.containerId).exec()
            try {
                // Two failed releases first: if they counted, the breaker would open on the first acquire.
                slots.forEach { limiter.release(it) }
                val acquires = (1..6).map { timed { limiter.acquire("agent:s") } }
                assertThat(acquires.map { it.first.storeUnavailable }).containsOnly(true)
                assertThat(acquires.take(3).all { it.second >= SLOW_MS }).`as`("first 3 acquires wait").isTrue()
                assertThat(acquires.drop(3).maxOf { it.second }).`as`("then open: fast").isLessThan(SLOW_MS)
                // Only the 3 acquires that reached the store queue a release; breaker refusals touch nothing.
                assertThat(limiter.slots.pendingReleaseCount).isEqualTo(3)
            } finally {
                docker.unpauseContainerCmd(slow.containerId).exec()
            }
        } finally {
            slow.stop()
        }
    }

    @Test
    fun `an Error thrown by the renewal stage does not stop the renewer`() {
        val real = windows()
        val holder = pod(ErrorOnceRenew(real))
        repeat(IN_FLIGHT) { checkNotNull(holder.acquire("agent:err").slot) }
        // The first tick's renewal throws an Error (past the stage guard); later ticks must still renew.
        Thread.sleep(LEASE_MS * 2)
        assertThat(pod(real).acquire("agent:err").slot).`as`("renewed after the Error").isNull()
    }

    @Test
    fun `renewals never count toward the breaker`() {
        val slow = GenericContainer(DockerImageName.parse("valkey/valkey:9.1.3-alpine")).withExposedPorts(6379)
        slow.start()
        val docker = DockerClientFactory.instance().client()
        try {
            val registry = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
            val limiter = pod(windows("redis://${slow.host}:${slow.firstMappedPort}"))
            limiter.meterRegistry = registry
            val renewFailures = {
                registry.find("openbank.mcp.rate_limit_store_unavailable").tag("operation", "slot_renew")
                    .counter()?.count() ?: 0.0
            }
            repeat(IN_FLIGHT) { checkNotNull(limiter.acquire("agent:renew").slot) }
            docker.pauseContainerCmd(slow.containerId).exec()
            try {
                // Positive control: at least two renewal ticks really fail while paused. Had they counted,
                // the breaker would now be open before any caller-facing call.
                val started = System.nanoTime()
                while (renewFailures() < 2 && elapsedMs(started) < LEASE_MS * 3) Thread.sleep(POLL_MS)
                assertThat(renewFailures()).`as`("renewal failures during the pause").isGreaterThanOrEqualTo(2.0)
                val acquires = (1..5).map { timed { limiter.check("agent:t") } }
                assertThat(acquires.map { it.first }).containsOnly(Outcome.UNAVAILABLE)
                assertThat(acquires.take(3).all { it.second >= SLOW_MS }).`as`("first 3 calls wait").isTrue()
            } finally {
                docker.unpauseContainerCmd(slow.containerId).exec()
            }
        } finally {
            slow.stop()
        }
    }

    @Test
    fun `any acquire re-arms a stopped renewer - a cap-full acquire included`() {
        val store = windows()
        val holder = pod(store)
        repeat(IN_FLIGHT) { checkNotNull(holder.acquire("agent:rearm").slot) }
        checkNotNull(holder.slots.renewer).cancel(false) // the renewal task died
        // Cap full: refused, but it must still re-arm the renewer before refusing.
        assertThat(holder.acquire("agent:rearm").slot).isNull()
        Thread.sleep(LEASE_MS * 2)
        assertThat(pod(store).acquire("agent:rearm").slot).`as`("held slots renewed again").isNull()
    }

    @Test
    fun `an Error thrown by the max-hold stage does not stop renewals`() {
        val store = windows()
        val slots = InFlightSlots(
            enabled = { true },
            max = { IN_FLIGHT },
            leaseMs = { LEASE_MS },
            shared = { store },
            onStoreFailure = { _, _ -> },
            maxHoldMs = { throw AssertionError("simulated Error in the max-hold stage") },
        )
        repeat(IN_FLIGHT) { checkNotNull(slots.acquire("agent:mh").slot) }
        Thread.sleep(LEASE_MS * 2)
        assertThat(pod(store).acquire("agent:mh").slot).`as`("renewed despite the max-hold Error").isNull()
    }

    @Test
    fun `hot-path cost of the shared windows against a local store`() {
        val limiter = pod().also { it.callsPerMinute = 100_000 }
        repeat(50) { limiter.check("agent:warmup") }
        val ms = (1..500).map { i -> timed { limiter.check("agent:lat-$i") }.second }.sorted()
        val p50 = ms[ms.size / 2]
        val p99 = ms[ms.size * 99 / 100]
        println("shared window check (2 Lua calls): p50=$p50 ms p99=$p99 ms max=${ms.last()} ms")
        assertThat(p99).isLessThan(TIMEOUT.toMillis())
    }

    private fun <T> timed(block: () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        val out = block()
        return out to elapsedMs(start)
    }

    private fun elapsedMs(since: Long) = (System.nanoTime() - since) / 1_000_000

    @Test
    fun `an unreachable store refuses, never admits`() {
        val dead = pod(windows("redis://127.0.0.1:1"))
        assertThat(dead.check("agent:z")).isEqualTo(Outcome.UNAVAILABLE)
        assertThat(dead.acquire("agent:z").slot).isNull()
    }

    private companion object {
        const val PER_MINUTE = 5
        const val IN_FLIGHT = 2
        const val LEASE_MS = 3_000L
        const val POLL_MS = 200L
        const val RECOVERY_ATTEMPTS = 25
        const val SLOW_MS = 250L
        const val MAX_HOLD_MS = 4_000L
        const val LONG_LEASE_MS = 60_000L
        val TIMEOUT: Duration = Duration.ofMillis(500)
        val HASHER = ValkeyKeyHasher("0123456789abcdef0123456789abcdef-test-only")
    }
}
