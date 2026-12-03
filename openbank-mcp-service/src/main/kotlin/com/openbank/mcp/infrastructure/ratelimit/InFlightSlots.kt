// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.ratelimit

import com.openbank.libs.domain.identifiers.Ids
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The per-caller in-flight cap of [McpRateLimiter]: this pod's own counters, or per-slot leases in the
 * shared store ([SharedRateLimitWindows.acquire]). Reads the limiter's settings through the lambdas, so
 * tests that change them on the limiter change them here. Store failures are reported to
 * [onStoreFailure] (metered and logged at a bounded rate by the limiter).
 */
class InFlightSlots internal constructor(
    private val enabled: () -> Boolean,
    private val max: () -> Int,
    private val leaseMs: () -> Long,
    private val shared: () -> SharedRateLimitWindows?,
    private val onStoreFailure: (RateLimitStoreOperation, Exception) -> Unit,
    /**
     * The longest a slot is renewed. Past it the renewer releases the slot, even if its call has not
     * ended. So a call stuck forever (no downstream timeout reached) cannot pin a caller's cap.
     */
    private val maxHoldMs: () -> Long = { DEFAULT_MAX_HOLD_MS },
) {
    private val inFlight = ConcurrentHashMap<String, Int>()

    /** Every shared slot this pod holds: token to (slot-set key, acquired at, monotonic ns). */
    private val held = ConcurrentHashMap<String, Pair<String, Long>>()
    private val renewerStarted = AtomicBoolean(false)

    /** One held in-flight slot. [token] names it in the shared semaphore. */
    class Slot internal constructor(val agentId: String, internal val token: String)

    /** The answer of [acquire]: a held [slot], or a refusal that says whether the store failed. */
    data class Acquisition(val slot: Slot?, val storeUnavailable: Boolean = false)

    /**
     * Reserves one in-flight slot for [agentId]. A non-null [Acquisition.slot] MUST be passed to
     * exactly one [release] (try/finally). A null slot is a refusal: the caller is at the cap, or the
     * store could not answer ([Acquisition.storeUnavailable], fail closed).
     *
     * Shared mode is a per-slot lease semaphore:
     * - The token is generated HERE, before the store call. A reply lost to a client-side timeout,
     *   after the server already took the slot, is therefore released by token on the failure path
     *   (the operation is idempotent).
     * - Every held slot is renewed by ONE batched call per tick, every third of the lease.
     * - A slot whose holder died stops being renewed, and expires on its own at most one lease after
     *   its last renewal, whatever the traffic on the same key.
     *
     * Accepted residual: an acquire that times out client-side but is applied by the server AFTER the
     * failure-path release has already run is not undone. That slot is held until its lease expires
     * (one lease, 30 s by default), never longer, because nothing renews it.
     */
    fun acquire(agentId: String): Acquisition {
        if (!enabled()) return Acquisition(Slot(agentId, ""))
        val store = shared()
            ?: return Acquisition(if (tryAcquireLocal(agentId)) Slot(agentId, "") else null)
        val key = "i:$agentId"
        val token = Ids.randomId().toString()
        val acquired = try {
            store.acquire(key, token, max(), leaseMs())
        } catch (e: RateLimitStoreUnavailableException) {
            onStoreFailure(RateLimitStoreOperation.SLOT_ACQUIRE, e)
            // The server may have taken the slot before the reply was lost. Return it OFF the request path
            // (no second synchronous store call, no second breaker count). If that fails too, the lease
            // expires on its own: nothing renews this token.
            RENEWER.execute { releaseQuietly(store, key, token) }
            return Acquisition(null, storeUnavailable = true)
        }
        // A definite "cap reached" wrote nothing: there is nothing to release.
        if (!acquired) return Acquisition(null)
        held[token] = key to System.nanoTime()
        startRenewer(store)
        return Acquisition(Slot(agentId, token))
    }

    /** Returns [slot]; idempotent, and never throws (a failed release expires with its lease). */
    fun release(slot: Slot) {
        if (!enabled()) return
        val store = shared()
        if (store == null) {
            releaseLocal(slot.agentId)
            return
        }
        held.remove(slot.token)
        releaseQuietly(store, "i:${slot.agentId}", slot.token)
    }

    /** Test hook: the holder "dies" (no release, no more renewals), as a crashed pod would. */
    internal fun abandon(slot: Slot) {
        held.remove(slot.token)
    }

    /** Slots this pod renews; for tests and the renewal metric. */
    internal val heldCount: Int get() = held.size

    private fun startRenewer(store: SharedRateLimitWindows) {
        if (!renewerStarted.compareAndSet(false, true)) return
        val period = leaseMs() / RENEWALS_PER_LEASE
        RENEWER.scheduleWithFixedDelay({ renewAll(store) }, period, period, TimeUnit.MILLISECONDS)
    }

    /** One batched store call per [RENEW_BATCH] slots; a failure is metered, never silent. */
    @Suppress("TooGenericExceptionCaught") // a renewal tick must never kill the scheduled task
    private fun renewAll(store: SharedRateLimitWindows) {
        val now = System.nanoTime()
        val maxHoldNs = maxHoldMs() * NANOS_PER_MS
        // Past the max hold: stop renewing and release, so a stuck call cannot pin the cap forever.
        held.entries.filter { now - it.value.second > maxHoldNs }.forEach { (token, slot) ->
            if (held.remove(token) != null) releaseQuietly(store, slot.first, token)
        }
        val snapshot = held.entries.map { it.value.first to it.key }
        snapshot.chunked(RENEW_BATCH).forEach { batch ->
            try {
                store.renewAll(batch, leaseMs())
            } catch (e: RateLimitStoreUnavailableException) {
                onStoreFailure(RateLimitStoreOperation.SLOT_RENEW, e)
            } catch (e: RuntimeException) {
                onStoreFailure(RateLimitStoreOperation.SLOT_RENEW, e)
            }
        }
    }

    private fun tryAcquireLocal(agentId: String): Boolean {
        var acquired = false
        inFlight.compute(agentId) { _, current ->
            val count = current ?: 0
            if (count < max()) {
                acquired = true
                count + 1
            } else {
                count
            }
        }
        return acquired
    }

    private fun releaseLocal(agentId: String) {
        inFlight.computeIfPresent(agentId) { _, count -> if (count <= 1) null else count - 1 }
    }

    private fun releaseQuietly(store: SharedRateLimitWindows, key: String, token: String) {
        try {
            store.release(key, token)
        } catch (e: RateLimitStoreUnavailableException) {
            onStoreFailure(RateLimitStoreOperation.SLOT_RELEASE, e)
        }
    }

    private companion object {
        const val RENEWALS_PER_LEASE = 3L
        const val DEFAULT_MAX_HOLD_MS = 120_000L
        const val NANOS_PER_MS = 1_000_000L

        /** Slots per renewal round trip: bounds one Lua call's size, not the number of calls per tick. */
        const val RENEW_BATCH = 500

        /**
         * One daemon thread, one batched call per tick: ~100 held slots cost one round trip, not 100.
         * Fixed DELAY, so a slow tick cannot pile up behind itself.
         */
        val RENEWER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mcp-in-flight-lease").apply { isDaemon = true }
        }
    }
}
