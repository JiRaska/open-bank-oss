// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.ratelimit

import com.openbank.libs.domain.identifiers.Ids
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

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
     * ended. Every tool call is bounded by its downstream timeouts (seconds), so a call still holding a
     * slot after 120 s is stuck by definition; releasing it cannot cut a live call short in practice.
     */
    private val maxHoldMs: () -> Long = { DEFAULT_MAX_HOLD_MS },
) {
    /**
     * Slots to return on the next renewal tick (key to token), released in one batched call. BOUNDED:
     * when full, the oldest entry is dropped and metered (`slot_release_dropped`); a dropped slot is
     * not lost, it expires with its lease because nothing renews it.
     */
    private val pendingReleases = ArrayBlockingQueue<Pair<String, String>>(MAX_PENDING_RELEASES)

    private val inFlight = ConcurrentHashMap<String, Int>()

    /** Every shared slot this pod holds: token to (slot-set key, acquired at, monotonic ns). */
    private val held = ConcurrentHashMap<String, Pair<String, Long>>()

    /** The scheduled renewal task; re-armed by [startRenewer] if it ever stops. Internal: tests stop it. */
    @Volatile
    internal var renewer: ScheduledFuture<*>? = null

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
        // First, before any refusal: every acquire re-arms a renewer that has stopped, so held slots
        // never silently lapse (a cap-full or breaker-refused acquire included).
        startRenewer(store)
        val key = "i:$agentId"
        val token = Ids.randomId().toString()
        val acquired = try {
            store.acquire(key, token, max(), leaseMs())
        } catch (e: RateLimitBreakerOpenException) {
            // Refused by the open breaker: the store was never called, so there is nothing to return.
            onStoreFailure(RateLimitStoreOperation.SLOT_ACQUIRE, e)
            return Acquisition(null, storeUnavailable = true)
        } catch (e: RateLimitStoreUnavailableException) {
            onStoreFailure(RateLimitStoreOperation.SLOT_ACQUIRE, e)
            // The server may have taken the slot before the reply was lost. Return it OFF the request path,
            // batched into the next renewal tick (no second synchronous store call; releases never count
            // toward the breaker). If that fails too, the lease expires on its own: nothing renews it.
            queueRelease(key, token)
            return Acquisition(null, storeUnavailable = true)
        }
        // A definite "cap reached" wrote nothing: there is nothing to release.
        if (!acquired) return Acquisition(null)
        held[token] = key to System.nanoTime()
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

    /** Releases waiting for the next tick; for tests. */
    internal val pendingReleaseCount: Int get() = pendingReleases.size

    /** Slots this pod renews; for tests and the renewal metric. */
    internal val heldCount: Int get() = held.size

    /** Starts the renewal task, or RE-ARMS it if it ever stopped, so held slots never silently lapse. */
    private fun startRenewer(store: SharedRateLimitWindows) {
        if (renewer?.isDone == false) return
        synchronized(this) {
            if (renewer?.isDone != false) {
                val period = leaseMs() / RENEWALS_PER_LEASE
                renewer = RENEWER.scheduleWithFixedDelay({ tick(store) }, period, period, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * One renewal tick. NOTHING may escape it: an exception out of a scheduled task cancels every later
     * run, and then every held slot lapses. Each stage is guarded on its own, so a failing release never
     * stops the renewals, and the whole body is guarded again against anything unforeseen.
     */
    @Suppress("TooGenericExceptionCaught") // a renewal tick must never kill the scheduled task
    private fun tick(store: SharedRateLimitWindows) {
        try {
            // Past the max hold: stop renewing and queue the release, so a stuck call cannot pin the cap.
            guarded(RateLimitStoreOperation.SLOT_RELEASE) {
                val now = System.nanoTime()
                val maxHoldNs = maxHoldMs() * NANOS_PER_MS
                held.entries.filter { now - it.value.second > maxHoldNs }.forEach { (token, slot) ->
                    if (held.remove(token) != null) queueRelease(slot.first, token)
                }
            }
            guarded(RateLimitStoreOperation.SLOT_RELEASE) {
                val batch = ArrayList<Pair<String, String>>()
                pendingReleases.drainTo(batch)
                batch.chunked(RENEW_BATCH).forEach { store.releaseAll(it) }
            }
            // One batched store call per RENEW_BATCH slots.
            guarded(RateLimitStoreOperation.SLOT_RENEW) {
                held.entries.map { it.value.first to it.key }
                    .chunked(RENEW_BATCH)
                    .forEach { store.renewAll(it, leaseMs()) }
            }
        } catch (e: VirtualMachineError) {
            throw e // OOM / stack overflow: the JVM is unhealthy, do not pretend otherwise
        } catch (e: Throwable) {
            // Anything else (an Error included): meter it and keep the task alive.
            onStoreFailure(RateLimitStoreOperation.SLOT_RENEW, e as? Exception ?: IllegalStateException(e))
        }
    }

    /** One stage of a tick: anything it throws (but a [VirtualMachineError]) is metered, never skips the next. */
    @Suppress("TooGenericExceptionCaught") // one stage failing must not skip the next
    private inline fun guarded(operation: RateLimitStoreOperation, block: () -> Unit) {
        try {
            block()
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            onStoreFailure(operation, e as? Exception ?: IllegalStateException(e))
        }
    }

    private fun queueRelease(key: String, token: String) {
        while (!pendingReleases.offer(key to token)) {
            if (pendingReleases.poll() != null) {
                onStoreFailure(
                    RateLimitStoreOperation.SLOT_RELEASE_DROPPED,
                    RateLimitStoreUnavailableException("pending slot releases full; oldest dropped, its lease expires"),
                )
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

    @Suppress("TooGenericExceptionCaught") // release() promises never to throw
    private fun releaseQuietly(store: SharedRateLimitWindows, key: String, token: String) {
        try {
            store.release(key, token)
        } catch (e: RuntimeException) {
            onStoreFailure(RateLimitStoreOperation.SLOT_RELEASE, e)
        }
    }

    private companion object {
        const val RENEWALS_PER_LEASE = 3L
        const val DEFAULT_MAX_HOLD_MS = 120_000L
        const val NANOS_PER_MS = 1_000_000L

        /** Pending releases held between ticks; past it the oldest is dropped (its lease still expires). */
        const val MAX_PENDING_RELEASES = 1_024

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
