// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.sync.Semaphore

/**
 * The one bound on concurrent product replays in a replica: backtest, explain and the publish
 * simulation gate all draw from it. A replay allocates in proportion to its portfolio, so this cap
 * (not the heap) decides how many run at once. A caller beyond it is refused with
 * [BacktestBusyException] (429 + Retry-After via libs-runtime), never queued.
 */
@ApplicationScoped
class ReplayPermits {
    private val semaphore = Semaphore(MAX_CONCURRENT)

    /** Free permits right now; for tests asserting that a failed run gave its permit back. */
    val available: Int get() = semaphore.availablePermits

    /** Runs [block] holding one permit; throws [BacktestBusyException] when none is free. */
    fun <T> withPermit(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    fun acquire() {
        if (!semaphore.tryAcquire()) throw BacktestBusyException()
    }

    fun release() = semaphore.release()

    companion object {
        const val MAX_CONCURRENT: Int = 2
    }
}
