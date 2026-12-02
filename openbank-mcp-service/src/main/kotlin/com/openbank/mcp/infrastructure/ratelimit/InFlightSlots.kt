// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.ratelimit

import com.openbank.libs.domain.identifiers.Ids
import org.jboss.logging.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The per-caller in-flight cap of [McpRateLimiter]: this pod's own counters, or per-slot leases in the
 * shared store ([SharedRateLimitWindows.acquire]). Reads the limiter's settings through the lambdas, so
 * tests that change them on the limiter change them here.
 */
class InFlightSlots internal constructor(
    private val enabled: () -> Boolean,
    private val max: () -> Int,
    private val leaseMs: () -> Long,
    private val shared: () -> SharedRateLimitWindows?,
) {
    private val inFlight = ConcurrentHashMap<String, Int>()

    /**
     * One held in-flight slot. [token] names it in the shared semaphore, so each slot is released,
     * renewed and expired on its own, never as part of one counter.
     */
    class Slot internal constructor(val agentId: String, internal val token: String) {
        @Volatile
        internal var renewal: ScheduledFuture<*>? = null
    }

    /**
     * Reserves one in-flight slot for [agentId], or null when the caller already holds the cap
     * (or the shared store cannot answer: refused, fail closed). Every non-null result MUST be passed
     * to exactly one [release] (try/finally).
     *
     * Shared mode is a per-slot lease semaphore ([SharedRateLimitWindows.acquire]):
     * - The token is generated HERE, before the store call. So a reply lost to a client-side timeout,
     *   after the server already took the slot, is still released by token, and the release runs on
     *   the failure path too (the operation is idempotent).
     * - While the call runs, the lease is renewed every third of the lease.
     * - A slot whose holder died (pod crash, killed thread) stops being renewed, and expires on its
     *   own at most one lease after the last renewal, whatever the traffic on the same key.
     */
    fun acquire(agentId: String): Slot? {
        if (!enabled()) return Slot(agentId, "")
        val store = shared() ?: return if (tryAcquireLocal(agentId)) Slot(agentId, "") else null
        val key = "i:$agentId"
        val token = Ids.randomId().toString()
        val acquired = try {
            store.acquire(key, token, max(), leaseMs())
        } catch (e: RateLimitStoreUnavailableException) {
            LOG.warnf("in-flight slot refused, shared store unavailable: %s", e.message)
            false
        }
        if (!acquired) {
            releaseQuietly(store, key, token)
            return null
        }
        val period = leaseMs() / RENEWALS_PER_LEASE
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
        if (!enabled()) return
        slot.renewal?.cancel(false)
        val store = shared()
        if (store == null) releaseLocal(slot.agentId) else releaseQuietly(store, "i:${slot.agentId}", slot.token)
    }

    private fun tryAcquireLocal(agentId: String): Boolean {
        var acquired = false
        inFlight.compute(agentId) { _, current ->
            val held = current ?: 0
            if (held < max()) {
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
            store.renew(key, token, leaseMs())
        } catch (e: RateLimitStoreUnavailableException) {
            LOG.warnf("in-flight lease not renewed: %s", e.message)
        }
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(InFlightSlots::class.java)
        const val RENEWALS_PER_LEASE = 3L

        /** One daemon thread renews every held shared slot; a renewal is one short store call. */
        val RENEWER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mcp-in-flight-lease").apply { isDaemon = true }
        }
    }
}
