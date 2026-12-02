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

/** The shared limiter store could not answer; [McpRateLimiter] refuses the call (fail closed). */
class RateLimitStoreUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Where [McpRateLimiter] keeps its windows and in-flight slots when they must hold across replicas.
 * Calls are BLOCKING. Every caller runs on a worker thread: the staff `/mcp` and the customer
 * `/customer/mcp` resources are plain blocking JAX-RS methods returning `Response`. A call from an
 * event-loop thread is refused, never blocked. Every failure throws [RateLimitStoreUnavailableException].
 */
interface SharedRateLimitWindows {
    /** Increments [key] and returns the new count; the first hit sets a [ttlSeconds] expiry. */
    fun hit(key: String, ttlSeconds: Long): Long

    /**
     * Takes one of [max] concurrent slots under [key] as the lease [token], valid [leaseMs]; false
     * when all are held. Each slot expires on its own (a sorted set scored by expiry), so a leaked
     * slot frees after its lease whatever else happens on the key. Idempotent per token.
     */
    fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean

    /** Extends a held lease; a no-op for a token that is no longer held. */
    fun renew(key: String, token: String, leaseMs: Long)

    /** Returns the slot [token]; idempotent. */
    fun release(key: String, token: String)
}

/**
 * Valkey implementation, in the same `mcp-valkey` the customer channel uses (ADR-0383 D5, #16590).
 * Keys are HMAC'd with the customer-store key secret ([ValkeyKeyHasher]): a staff agent id or a
 * memory-mode customer subject never appears in a key in clear. Each operation is ONE Lua call, so a
 * counter is never left without its TTL and a slot count never goes below zero.
 */
class ValkeyRateLimitWindows(
    private val redis: ReactiveRedisDataSource,
    private val timeout: Duration,
    private val hasher: ValkeyKeyHasher,
) : SharedRateLimitWindows {

    override fun hit(key: String, ttlSeconds: Long): Long =
        eval(INCR_WITH_TTL, "w:" + hasher.hash(key), (ttlSeconds * MILLIS).toString())

    override fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean =
        eval(ACQUIRE, "f:" + hasher.hash(key), token, max.toString(), leaseMs.toString()) == 1L

    override fun renew(key: String, token: String, leaseMs: Long) {
        eval(RENEW, "f:" + hasher.hash(key), token, leaseMs.toString())
    }

    override fun release(key: String, token: String) {
        eval(RELEASE, "f:" + hasher.hash(key), token)
    }

    @Suppress("TooGenericExceptionCaught", "SpreadOperator") // any client or parse failure must fail closed
    private fun eval(script: String, key: String, vararg args: String): Long = try {
        // Both callers are blocking JAX-RS resources on worker threads (McpEndpoint, CustomerMcpEndpoint;
        // no @NonBlocking anywhere in this service). If that ever changes, refuse rather than block an event loop.
        if (io.vertx.core.Context.isOnEventLoopThread()) {
            throw RateLimitStoreUnavailableException("rate-limit store called on an event-loop thread")
        }
        redis.execute("EVAL", script, "1", "$KEY_PREFIX$key", *args)
            .await().atMost(timeout)
            ?.toLong()
            ?: throw RateLimitStoreUnavailableException("rate-limit store gave no reply")
    } catch (e: RateLimitStoreUnavailableException) {
        throw e
    } catch (e: Exception) {
        throw RateLimitStoreUnavailableException("rate-limit store unavailable", e)
    }

    companion object {
        const val KEY_PREFIX = "mcp:staff:rl:"
        private const val MILLIS = 1000L

        const val INCR_WITH_TTL =
            "local c = redis.call('INCR', KEYS[1]) " +
                "if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end " +
                "return c"

        /** Server time in ms: lease expiries never depend on a pod clock. */
        private const val NOW =
            "local t = redis.call('TIME') local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) "

        /** The whole set expires this long after its newest lease: garbage collection only. */
        private const val SET_GRACE_MS = 10_000L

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

        /** KEYS[1] the slot set; ARGV[1] token, ARGV[2] lease ms. Extends only a lease still held. */
        const val RENEW = NOW +
            "if redis.call('ZSCORE', KEYS[1], ARGV[1]) then " +
            "redis.call('ZADD', KEYS[1], 'XX', now + tonumber(ARGV[2]), ARGV[1]) " +
            "redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]) + $SET_GRACE_MS) return 1 end " +
            "return 0"

        /** KEYS[1] the slot set; ARGV[1] token. */
        const val RELEASE = "return redis.call('ZREM', KEYS[1], ARGV[1])"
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
