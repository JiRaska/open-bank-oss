// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.ratelimit

import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-caller rate limit and concurrency cap on `tools/call` (#2409, ADR-0383 D5).
 *
 * **Why this is a control and not throughput management.** Every MCP read tool fans out into
 * consent-service *and* one of account / balance / transaction-service (see
 * `infrastructure/read/RealAccountReadPort`), so an unthrottled MCP surface is an amplification
 * vector into four services, three of them on the money path. Authorization cannot bound it: a
 * governed agent is *supposed* to be able to read the accounts its consent grants, so the only
 * thing separating "an agent answering a question" from "an agent draining a consent's whole
 * transaction history in a loop" is the rate. The `mcp-anonymous` charter already declares
 * `limits: { runs_per_day: 1000 }` in `openbank-libs/governance/agents.yaml`; until now nothing
 * read it, and the declared limit was documentation.
 *
 * **It runs BEFORE the policy decision.** The PDP is an out-of-process call, so a limiter placed
 * after it lets a flood of calls that are going to be denied anyway cost one PDP round trip each,
 * unbounded. Keyed by the resolved caller identity, so one noisy caller cannot spend another's
 * window. A request with NO resolvable caller shares a single small anonymous bucket
 * ([checkAnonymous]), so unauthenticated floods are bounded too without a per-source key the
 * caller could rotate. [tryAcquire] / [release] additionally cap concurrent in-flight calls per
 * caller, which the time windows cannot: a slow tool call holds a connection for seconds.
 *
 * Two windows, because they answer different questions: the per-minute window bounds the burst
 * (the amplification/DoS shape), the per-day window is the charter's `runs_per_day` budget.
 *
 * **Shared across replicas (`openbank.mcp.rate-limit.store=valkey`), in-process otherwise.** With N
 * replicas a per-pod counter gives a caller N x every limit (the `VopRateLimiter` lesson), and a pod
 * roll resets it. So in a deployment the windows and the in-flight slots live in `mcp-valkey`
 * ([ValkeyRateLimitWindows], selected at boot by [RateLimitStoreSelection]), and the configured values
 * are the TOTAL whatever the replica count. That is what lets mcp-service scale with an HPA. A store
 * failure refuses the call ([Outcome.UNAVAILABLE]) and never admits it. `memory` (this pod's own maps,
 * below) remains for tests, dev and a single replica, and a production launch on it logs a WARN.
 * In-flight slots are leases ([acquire]): a slot whose holder died expires on its own.
 */
@ApplicationScoped
class McpRateLimiter @Inject constructor(
    @ConfigProperty(name = "openbank.mcp.rate-limit.enabled", defaultValue = "true")
    var enabled: Boolean,
    @ConfigProperty(name = "openbank.mcp.rate-limit.calls-per-minute", defaultValue = DEFAULT_PER_MINUTE_STR)
    var callsPerMinute: Int,
    /** Mirrors the `mcp-anonymous` charter's `limits.runs_per_day` (agents.yaml). */
    @ConfigProperty(name = "openbank.mcp.rate-limit.calls-per-day", defaultValue = DEFAULT_PER_DAY_STR)
    var callsPerDay: Int,
    /** Small shared per-minute budget for requests with no resolvable caller (all of them, together). */
    @ConfigProperty(name = "openbank.mcp.rate-limit.anonymous-calls-per-minute", defaultValue = DEFAULT_ANON_STR)
    var anonymousCallsPerMinute: Int,
    /** Max concurrent in-flight tool calls per caller; the excess is throttled like a burst. */
    @ConfigProperty(name = "openbank.mcp.rate-limit.max-in-flight", defaultValue = DEFAULT_IN_FLIGHT_STR)
    var maxInFlight: Int,
    /**
     * Lease of one shared in-flight slot, renewed every third of it while the call runs. It bounds
     * how long a slot whose holder died stays held.
     */
    @ConfigProperty(name = "openbank.mcp.rate-limit.in-flight-lease-ms", defaultValue = DEFAULT_LEASE_MS_STR)
    var inFlightLeaseMs: Long = DEFAULT_LEASE_MS,
    /** The store chosen at boot; null (tests, `withDefaults`) = this pod's own counters. */
    storeSelection: RateLimitStoreSelection? = null,
) {
    init {
        require(inFlightLeaseMs >= MIN_LEASE_MS) { "in-flight lease must be at least $MIN_LEASE_MS ms" }
    }

    /**
     * Shared windows when `openbank.mcp.rate-limit.store=valkey`: every replica counts in one place,
     * so the configured limits are the TOTAL whatever the replica count. A store failure refuses the
     * call ([Outcome.UNAVAILABLE], no slot), never admits it. Overridden by tests.
     */
    internal var shared: SharedRateLimitWindows? = storeSelection?.shared

    /** Not injected: no `Clock` producer bean exists in this service. Overridden by tests. */
    var clock: Clock = Clock.systemUTC()

    private val counters = ConcurrentHashMap<String, AtomicLong>()
    private val inFlight = ConcurrentHashMap<String, Int>()
    private val lastPrunedMinute = AtomicLong(Long.MIN_VALUE)
    private val pruneRuns = AtomicLong()

    /**
     * Consumes one slot for [agentId] and reports whether the call is within both windows.
     *
     * Fails CLOSED by construction: there is no store to be unavailable, and an unexpected agent id
     * simply gets its own fresh window rather than bypassing the check.
     */
    fun check(agentId: String): Outcome = consume("c:$agentId", callsPerMinute)

    /**
     * Consumes one slot from the single shared bucket for requests with no resolvable caller. The
     * key lives in a different namespace from [check]'s, so no caller id can collide with it.
     */
    fun checkAnonymous(): Outcome = consume(ANONYMOUS_KEY, anonymousCallsPerMinute)

    /**
     * Consumes one slot of a coarse SHARED bucket (e.g. one customer-MCP client across all its
     * users and proof keys, ADR-0383 D5.3) with its own, larger per-minute budget. Own key namespace.
     * MINUTE-ONLY: the per-caller daily budget ([callsPerDay]) would make a shared bucket a daily cap
     * across every caller sharing it (review of #16721).
     */
    fun checkShared(key: String): Outcome = consume("s:$key", sharedCallsPerMinute, daily = false)

    /** Per-minute budget of a [checkShared] bucket. Not injected: overridden by tests. */
    var sharedCallsPerMinute: Int = DEFAULT_SHARED_PER_MINUTE

    /**
     * One held in-flight slot. [token] names it in the shared semaphore, so each slot is released,
     * renewed and expired on its own, never as part of one counter.
     */
    class Slot internal constructor(val agentId: String, internal val token: String) {
        @Volatile
        internal var renewal: ScheduledFuture<*>? = null
    }

    /**
     * Reserves one in-flight slot for [agentId], or null when the caller already holds [maxInFlight]
     * (or the shared store cannot answer: refused, fail closed). Every non-null result MUST be passed
     * to exactly one [release] (try/finally).
     *
     * Shared mode is a per-slot lease semaphore ([SharedRateLimitWindows.acquire]):
     * - The token is generated HERE, before the store call. So a reply lost to a client-side timeout,
     *   after the server already took the slot, is still released by token, and the release runs on
     *   the failure path too (the operation is idempotent).
     * - While the call runs, the lease is renewed every [inFlightLeaseMs]/3.
     * - A slot whose holder died (pod crash, killed thread) stops being renewed, and expires on its
     *   own at most [inFlightLeaseMs] after the last renewal, whatever the traffic on the same key.
     */
    fun acquire(agentId: String): Slot? {
        if (!enabled) return Slot(agentId, "")
        val store = shared ?: return if (tryAcquireLocal(agentId)) Slot(agentId, "") else null
        val key = "i:$agentId"
        val token = UUID.randomUUID().toString()
        val acquired = try {
            store.acquire(key, token, maxInFlight, inFlightLeaseMs)
        } catch (e: RateLimitStoreUnavailableException) {
            LOG.warnf("in-flight slot refused, shared store unavailable: %s", e.message)
            false
        }
        if (!acquired) {
            releaseQuietly(store, key, token)
            return null
        }
        val period = inFlightLeaseMs / RENEWALS_PER_LEASE
        return Slot(agentId, token).also { slot ->
            slot.renewal = RENEWER.scheduleAtFixedRate(
                { renewQuietly(store, key, token) },
                period,
                period,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /** Returns [slot]; idempotent, and never throws (a failed release expires with its lease). */
    fun release(slot: Slot) {
        if (!enabled) return
        slot.renewal?.cancel(false)
        val store = shared
        if (store == null) releaseLocal(slot.agentId) else releaseQuietly(store, "i:${slot.agentId}", slot.token)
    }

    /** In-process mode only (tests, one replica): [acquire] without a handle. */
    fun tryAcquire(agentId: String): Boolean = !enabled || tryAcquireLocal(agentId)

    /** In-process mode only: returns a slot taken by [tryAcquire]. */
    fun release(agentId: String) {
        if (enabled) releaseLocal(agentId)
    }

    private fun tryAcquireLocal(agentId: String): Boolean {
        var acquired = false
        inFlight.compute(agentId) { _, current ->
            val held = current ?: 0
            if (held < maxInFlight) {
                acquired = true
                held + 1
            } else {
                held
            }
        }
        return acquired
    }

    private fun releaseLocal(agentId: String) {
        inFlight.computeIfPresent(agentId) { _, held -> if (held <= 1) null else held - 1 }
    }

    private fun releaseQuietly(store: SharedRateLimitWindows, key: String, token: String) {
        try {
            store.release(key, token)
        } catch (e: RateLimitStoreUnavailableException) {
            LOG.warnf("in-flight slot not returned (it expires with its lease): %s", e.message)
        }
    }

    private fun renewQuietly(store: SharedRateLimitWindows, key: String, token: String) {
        try {
            store.renew(key, token, inFlightLeaseMs)
        } catch (e: RateLimitStoreUnavailableException) {
            LOG.warnf("in-flight lease not renewed: %s", e.message)
        }
    }

    /**
     * True for the FIRST throttled request of [agentId] (null = the anonymous bucket) in the current
     * minute, so a flood writes at most one audit row per window per bucket; every request is still
     * metered by the caller. This keeps a throttled flood from becoming an unbounded audit-write
     * amplifier.
     */
    fun shouldAuditThrottle(agentId: String?): Boolean {
        val now = Instant.now(clock).epochSecond
        val key = agentId?.let { "c:$it" } ?: ANONYMOUS_KEY
        // Refusal-only traffic reaches this without ever calling consume(): prune here too, or a
        // flood of distinct refused subjects grows the map without bound (review of #16721).
        pruneExpired(now)
        val window = "$key|t|${now / SECONDS_PER_MINUTE}"
        // Audit de-duplication is not a security bound: on a store failure fall back to this pod's
        // own window (at most one row per pod per minute) rather than auditing every refusal.
        val first = shared?.let { store ->
            try {
                store.hit(window, SECONDS_PER_MINUTE + GRACE_SECONDS)
            } catch (_: RateLimitStoreUnavailableException) {
                null
            }
        } ?: hit(window)
        return first == 1L
    }

    private fun consume(key: String, perMinute: Int, daily: Boolean = true): Outcome {
        if (!enabled) return Outcome.ALLOWED
        val now = Instant.now(clock).epochSecond
        val minuteKey = "$key|m|${now / SECONDS_PER_MINUTE}"
        val dayKey = "$key|d|${now / SECONDS_PER_DAY}"
        shared?.let { store ->
            return try {
                val minute = store.hit(minuteKey, SECONDS_PER_MINUTE + GRACE_SECONDS)
                when {
                    minute > perMinute -> Outcome.THROTTLED_BURST
                    daily && store.hit(dayKey, SECONDS_PER_DAY + GRACE_SECONDS) > callsPerDay ->
                        Outcome.THROTTLED_DAILY
                    else -> Outcome.ALLOWED
                }
            } catch (e: RateLimitStoreUnavailableException) {
                LOG.warnf("call refused, shared rate-limit store unavailable: %s", e.message)
                Outcome.UNAVAILABLE
            }
        }
        pruneExpired(now)
        val minute = hit(minuteKey)
        val day = if (daily) hit(dayKey) else 0L
        return when {
            minute > perMinute -> Outcome.THROTTLED_BURST
            daily && day > callsPerDay -> Outcome.THROTTLED_DAILY
            else -> Outcome.ALLOWED
        }
    }

    /** Live window counters held; for the bounded-growth test. */
    internal val trackedWindows: Int get() = counters.size

    /** Full prune scans performed; for the once-per-minute test. */
    internal val pruneRunCount: Long get() = pruneRuns.get()

    private fun hit(key: String): Long = counters.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()

    /**
     * Drops counters for windows that have already closed, so the map cannot grow without bound on
     * a long-lived pod. Only ELAPSED windows are removed — never a live one, which would hand a
     * caller a fresh budget by filling the map (an eviction policy that forgets current usage is a
     * rate limiter with a bypass).
     */
    private fun pruneExpired(now: Long) {
        if (counters.size <= MAX_TRACKED_WINDOWS) return
        // At most one full scan per minute window: over the cap, every call used to rescan the whole
        // map, an O(n) cost per request exactly while under flood (review of #16721).
        val minute = now / SECONDS_PER_MINUTE
        val previous = lastPrunedMinute.get()
        if (previous == minute || !lastPrunedMinute.compareAndSet(previous, minute)) return
        pruneRuns.incrementAndGet()
        val liveMinute = "|m|${now / SECONDS_PER_MINUTE}"
        val liveDay = "|d|${now / SECONDS_PER_DAY}"
        val liveThrottle = "|t|${now / SECONDS_PER_MINUTE}"
        counters.keys.removeIf { !it.endsWith(liveMinute) && !it.endsWith(liveDay) && !it.endsWith(liveThrottle) }
    }

    enum class Outcome(val reason: String?) {
        ALLOWED(null),
        THROTTLED_BURST("rate limit exceeded"),
        THROTTLED_DAILY("daily call budget exhausted"),

        /** The shared store could not answer: refused, fail closed. */
        UNAVAILABLE("rate limit store unavailable"),
    }

    /** Reason text for a call refused by the in-flight cap (same throttled error family). */
    val inFlightReason: String get() = "too many concurrent calls"

    companion object {
        /** Coarse per-client cap on the customer channel's pre-verify path (ADR-0383 D5.3). */
        const val DEFAULT_SHARED_PER_MINUTE = 600

        /** The documented defaults, for code that builds a limiter outside CDI (tests). */
        fun withDefaults() = McpRateLimiter(
            enabled = true,
            callsPerMinute = DEFAULT_PER_MINUTE,
            callsPerDay = DEFAULT_PER_DAY,
            anonymousCallsPerMinute = DEFAULT_ANON,
            maxInFlight = DEFAULT_IN_FLIGHT,
        )

        /**
         * A judgement call with no production traffic behind it — tune from the tool-call metrics,
         * not from taste. An agent answering one user question makes single-digit tool calls; 60/min
         * leaves an order of magnitude of headroom while making a scripted sweep of a consent's
         * transaction history impractical.
         */
        private const val DEFAULT_PER_MINUTE = 60
        const val DEFAULT_PER_MINUTE_STR = "60"

        /** The charter's `runs_per_day`. */
        private const val DEFAULT_PER_DAY = 1000
        const val DEFAULT_PER_DAY_STR = "1000"

        private const val DEFAULT_ANON = 10
        const val DEFAULT_ANON_STR = "10"

        private const val DEFAULT_IN_FLIGHT = 4
        const val DEFAULT_IN_FLIGHT_STR = "4"

        private const val ANONYMOUS_KEY = "anonymous"

        private const val SECONDS_PER_MINUTE = 60L

        /** A shared window outlives its period slightly so a clock-edge hit never lands on an expired key. */
        private const val GRACE_SECONDS = 10L

        const val DEFAULT_LEASE_MS = 30_000L
        const val DEFAULT_LEASE_MS_STR = "30000"
        private const val MIN_LEASE_MS = 3_000L
        private const val RENEWALS_PER_LEASE = 3L

        /** One daemon thread renews every held shared slot; a renewal is one short store call. */
        private val RENEWER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mcp-in-flight-lease").apply { isDaemon = true }
        }
        private val LOG = org.jboss.logging.Logger.getLogger(McpRateLimiter::class.java)
        private const val SECONDS_PER_DAY = 86_400L

        /** Above this many tracked windows, [pruneExpired] sweeps the closed ones. */
        private const val MAX_TRACKED_WINDOWS = 10_000
    }
}
