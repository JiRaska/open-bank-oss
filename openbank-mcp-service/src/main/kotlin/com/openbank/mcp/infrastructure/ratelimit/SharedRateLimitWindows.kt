// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.ratelimit

import com.openbank.mcp.infrastructure.customer.ValkeyKeyHasher
import io.quarkus.redis.datasource.ReactiveRedisDataSource
import io.quarkus.runtime.LaunchMode
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The shared limiter-store operation that failed: a closed enum, safe as a metric tag. */
enum class RateLimitStoreOperation { WINDOW, SLOT_ACQUIRE, SLOT_RENEW, SLOT_RELEASE, SLOT_RELEASE_DROPPED }

/** The shared limiter store could not answer; [McpRateLimiter] refuses the call (fail closed). */
open class RateLimitStoreUnavailableException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/** Refused by the open brownout breaker: the store was NOT called, so nothing needs undoing. */
class RateLimitBreakerOpenException : RateLimitStoreUnavailableException("rate-limit store breaker open")

/**
 * Where [McpRateLimiter] keeps its windows and in-flight slots when they must hold across replicas.
 * Calls are BLOCKING. Every caller runs on a worker thread: the staff `/mcp` and the customer
 * `/customer/mcp` resources are plain blocking JAX-RS methods returning `Response`. A call from an
 * event-loop thread is refused, never blocked. Every failure throws [RateLimitStoreUnavailableException].
 */
interface SharedRateLimitWindows {
    /**
     * Increments the counter of [key] for the CURRENT window of [windowSeconds] and returns it. The
     * window index comes from the store's own clock (server TIME), never a pod clock, so every replica
     * counts into the same window whatever its local time.
     */
    fun hit(key: String, windowSeconds: Long): Long

    /**
     * Takes one of [max] concurrent slots under [key] as the lease [token], valid [leaseMs]; false
     * when all are held. Each slot expires on its own (a sorted set scored by expiry), so a leaked
     * slot frees after its lease whatever else happens on the key. Idempotent per token.
     */
    fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean

    /** Extends every lease in [held] (key to token) that is still held, in one round trip. */
    fun renewAll(held: List<Pair<String, String>>, leaseMs: Long)

    /** Returns the slot [token]; idempotent. */
    fun release(key: String, token: String)

    /** Returns every slot in [held] (key to token) in one round trip; idempotent. */
    fun releaseAll(held: List<Pair<String, String>>) = held.forEach { (key, token) -> release(key, token) }
}

/**
 * Valkey implementation, in the same `mcp-valkey` the customer channel uses (ADR-0383 D5, #16590).
 * Keys are HMAC'd with the customer-store key secret ([ValkeyKeyHasher]): a staff agent id or a
 * memory-mode customer subject never appears in a key in clear. Each operation is ONE Lua call, so a
 * counter is never left without its TTL and a slot count never goes below zero.
 *
 * FAIL-FAST BREAKER. Every call blocks a JAX-RS worker for up to [timeout]. In a brownout (a store
 * answering slowly, not refusing), every staff and anonymous request would hold a worker for the full
 * timeout and starve the pool. After [BREAKER_THRESHOLD] consecutive failures the breaker opens for
 * [BREAKER_OPEN_MS]: calls throw at once without touching the store, which is the same refusal, just
 * fast. One call is let through after the pause (half-open). A success closes the breaker.
 */
class ValkeyRateLimitWindows(
    private val redis: ReactiveRedisDataSource,
    private val timeout: Duration,
    private val hasher: ValkeyKeyHasher,
    /** Monotonic nanoseconds (never the wall clock, which can step). Overridable by tests. */
    private val clock: () -> Long = System::nanoTime,
) : SharedRateLimitWindows {
    private val consecutiveFailures = AtomicInteger()
    private val openUntil = AtomicLong(CLOSED)

    override fun hit(key: String, windowSeconds: Long): Long =
        eval(INCR_WINDOW, listOf("w:" + hasher.hash(key)), listOf(windowSeconds.toString(), GRACE_SECONDS.toString()))

    override fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean =
        eval(ACQUIRE, listOf("f:" + hasher.hash(key)), listOf(token, max.toString(), leaseMs.toString())) == 1L

    override fun renewAll(held: List<Pair<String, String>>, leaseMs: Long) {
        if (held.isEmpty()) return
        val keys = held.map { "f:" + hasher.hash(it.first) }
        // Renewals are background work: they must neither open the breaker nor take its half-open probe.
        eval(RENEW_ALL, keys, listOf(leaseMs.toString()) + held.map { it.second }, counted = false)
    }

    override fun release(key: String, token: String) {
        eval(RELEASE, listOf("f:" + hasher.hash(key)), listOf(token), counted = false)
    }

    override fun releaseAll(held: List<Pair<String, String>>) {
        if (held.isEmpty()) return
        eval(RELEASE_ALL, held.map { "f:" + hasher.hash(it.first) }, held.map { it.second }, counted = false)
    }

    /** True while the breaker refuses calls without touching the store. */
    internal val breakerOpen: Boolean get() = openUntil.get().let { it != CLOSED && clock() - it < 0 }

    /**
     * Open: refuse fast. Half-open: exactly one caller wins the CAS and probes the store. An uncounted
     * call (a release or a renewal: background work) is refused while the breaker is open and never
     * probes: it must not decide the breaker's state, so a brownout is judged on caller-facing calls
     * alone. Returns the breaker state this call observed (or set, for the probe).
     */
    private fun admitThroughBreaker(counted: Boolean): Long {
        val now = clock()
        val until = openUntil.get()
        val open = until != CLOSED && now - until < 0
        val probe = counted && until != CLOSED && !open
        val probing = now + BREAKER_OPEN_NS
        if (open || (probe && !openUntil.compareAndSet(until, probing))) throw RateLimitBreakerOpenException()
        return if (probe) probing else until
    }

    @Suppress("TooGenericExceptionCaught", "SpreadOperator") // any client or parse failure must fail closed
    private fun eval(script: String, keys: List<String>, args: List<String>, counted: Boolean = true): Long {
        val observed = admitThroughBreaker(counted)
        var cause: Exception? = null
        val reply = try {
            // Both callers are blocking JAX-RS resources on worker threads (McpEndpoint, CustomerMcpEndpoint;
            // no @NonBlocking anywhere in this service). If that ever changes, refuse rather than block an event loop.
            check(!io.vertx.core.Context.isOnEventLoopThread()) { "rate-limit store called on an event-loop thread" }
            val full = keys.map { "$KEY_PREFIX$it" }
            val command = listOf(script, full.size.toString()) + full + args
            redis.execute("EVAL", *command.toTypedArray()).await().atMost(timeout)?.toLong()
        } catch (e: Exception) {
            cause = e
            null
        }
        if (reply == null) {
            // Only caller-facing calls count: one failed call is one count, whatever cleanup follows it.
            // Closed -> open at the threshold. A failed half-open probe needs nothing here: its CAS already
            // pushed the window out, so the breaker is open again for a full pause from the probe.
            if (counted && consecutiveFailures.incrementAndGet() >= BREAKER_THRESHOLD) {
                openUntil.compareAndSet(CLOSED, clock() + BREAKER_OPEN_NS)
            }
            throw RateLimitStoreUnavailableException("rate-limit store unavailable", cause)
        }
        if (counted) {
            consecutiveFailures.set(0)
            // Close only the state this call observed: a concurrent re-open is never overwritten.
            if (observed != CLOSED) openUntil.compareAndSet(observed, CLOSED)
        }
        return reply
    }

    companion object {
        const val KEY_PREFIX = "mcp:staff:rl:"
        const val BREAKER_THRESHOLD = 3
        const val BREAKER_OPEN_MS = 5_000L
        private const val BREAKER_OPEN_NS = BREAKER_OPEN_MS * 1_000_000L
        private const val CLOSED = Long.MIN_VALUE

        /** A window key outlives its window by this much, so a hit at the boundary never lands on an expired key. */
        private const val GRACE_SECONDS = 10L

        /** Server time in ms: lease expiries never depend on a pod clock. */
        private const val NOW =
            "local t = redis.call('TIME') local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) "

        /** The whole set expires this long after its newest lease: garbage collection only. */
        private const val SET_GRACE_MS = 10_000L

        /**
         * KEYS[1] the base key; ARGV[1] window seconds, ARGV[2] grace seconds. The window index is
         * TIME / window on the SERVER. The key is built from KEYS[1] in the script; the store is
         * standalone/Sentinel, never cluster-sharded.
         */
        const val INCR_WINDOW =
            "local t = redis.call('TIME') " +
                "local w = tonumber(ARGV[1]) " +
                "local k = KEYS[1] .. ':' .. math.floor(tonumber(t[1]) / w) " +
                "local c = redis.call('INCR', k) " +
                "if c == 1 then redis.call('PEXPIRE', k, (w + tonumber(ARGV[2])) * 1000) end " +
                "return c"

        /**
         * KEYS[1] the slot set; ARGV[1] token, ARGV[2] cap, ARGV[3] lease ms. Drops expired leases,
         * then admits if under the cap. A token already held answers 1 (a retried acquire is idempotent).
         */
        const val ACQUIRE = NOW +
            "redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now) " +
            "if redis.call('ZSCORE', KEYS[1], ARGV[1]) then return 1 end " +
            "if redis.call('ZCARD', KEYS[1]) < tonumber(ARGV[2]) then " +
            "redis.call('ZADD', KEYS[1], now + tonumber(ARGV[3]), ARGV[1]) " +
            "redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[3]) + $SET_GRACE_MS) return 1 end " +
            "return 0"

        /**
         * KEYS[i] slot sets; ARGV[1] lease ms, ARGV[i+1] the token held in KEYS[i]. Extends each lease
         * still held (XX), in one round trip for every slot this pod holds. Returns how many it renewed.
         */
        const val RENEW_ALL = NOW +
            "local n = 0 " +
            "for i = 1, #KEYS do " +
            "if redis.call('ZSCORE', KEYS[i], ARGV[i + 1]) then " +
            "redis.call('ZADD', KEYS[i], 'XX', now + tonumber(ARGV[1]), ARGV[i + 1]) " +
            "redis.call('PEXPIRE', KEYS[i], tonumber(ARGV[1]) + $SET_GRACE_MS) n = n + 1 end end " +
            "return n"

        /** KEYS[1] the slot set; ARGV[1] token. */
        const val RELEASE = "return redis.call('ZREM', KEYS[1], ARGV[1])"

        /** KEYS[i] slot sets; ARGV[i] the token to return from KEYS[i]. Returns how many were held. */
        const val RELEASE_ALL =
            "local n = 0 for i = 1, #KEYS do n = n + redis.call('ZREM', KEYS[i], ARGV[i]) end return n"
    }
}

/**
 * Selects the limiter's store once, at BOOT (`@Startup`: `@ApplicationScoped` alone is lazy).
 * `openbank.mcp.rate-limit.store`: `memory` (one pod's counters — dev, tests, single replica) or
 * `valkey` (shared across replicas). With `valkey`, a missing host, password or key secret refuses to
 * boot. A production launch with `memory` logs a WARN: every replica then multiplies the budget.
 */
@Startup
@ApplicationScoped
class RateLimitStoreSelection @Inject constructor(
    @ConfigProperty(name = "openbank.mcp.rate-limit.store", defaultValue = STORE_MEMORY) store: String,
    @ConfigProperty(name = "openbank.mcp.rate-limit.store-timeout-ms", defaultValue = "250") timeoutMs: Long,
    @ConfigProperty(name = "quarkus.redis.hosts") redisHosts: Optional<String>,
    @ConfigProperty(name = "quarkus.redis.password") redisPassword: Optional<String>,
    @ConfigProperty(name = "mcp.customer.key-hmac-secret") keyHmacSecret: Optional<String>,
    redis: Instance<ReactiveRedisDataSource>,
    launchMode: LaunchMode,
) {
    val shared: SharedRateLimitWindows? = when (store.trim().lowercase()) {
        STORE_MEMORY -> {
            if (launchMode == LaunchMode.NORMAL) {
                LOG.warn(
                    "openbank.mcp.rate-limit.store=memory: per-pod budgets, so N replicas give a caller N x " +
                        "the configured limits",
                )
            }
            null
        }
        STORE_VALKEY -> {
            check(timeoutMs in 1..MAX_TIMEOUT_MS) {
                "openbank.mcp.rate-limit.store-timeout-ms must be between 1 and $MAX_TIMEOUT_MS, was $timeoutMs"
            }
            check(redisHosts.filter { it.isNotBlank() }.isPresent && redis.isResolvable) {
                "openbank.mcp.rate-limit.store=valkey but no Redis client is configured (quarkus.redis.hosts)"
            }
            check(redisPassword.filter { it.isNotBlank() }.isPresent) {
                "openbank.mcp.rate-limit.store=valkey but no Valkey password is configured (quarkus.redis.password)"
            }
            val secret = keyHmacSecret.filter { it.isNotBlank() }.orElseThrow {
                IllegalStateException(
                    "openbank.mcp.rate-limit.store=valkey but mcp.customer.key-hmac-secret is not set",
                )
            }
            ValkeyRateLimitWindows(redis.get(), Duration.ofMillis(timeoutMs), ValkeyKeyHasher(secret))
        }
        else -> error("openbank.mcp.rate-limit.store must be '$STORE_MEMORY' or '$STORE_VALKEY', was '$store'")
    }

    companion object {
        const val STORE_MEMORY = "memory"
        const val STORE_VALKEY = "valkey"
        private const val MAX_TIMEOUT_MS = 2000L
        private val LOG = Logger.getLogger(RateLimitStoreSelection::class.java)
    }
}
