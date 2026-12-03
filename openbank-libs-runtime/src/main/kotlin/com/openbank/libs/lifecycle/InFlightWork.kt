// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lifecycle

import java.time.Duration
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Counts units of work that have started and not yet finished, and lets a caller wait — bounded —
 * until the count reaches zero. Pure JVM so the drain logic is unit-testable without a container.
 *
 * Never goes negative: a finish observed without its start (the bean was created mid-execution,
 * so the start event predates it) is ignored rather than allowed to under-count a later job.
 */
class InFlightWork {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var count = 0

    fun started() = lock.withLock { count++ }

    fun finished() = lock.withLock {
        if (count > 0) count--
        if (count == 0) idle.signalAll()
    }

    fun current(): Int = lock.withLock { count }

    /** True when idle was reached within [timeout]; false when the bound elapsed first. */
    fun awaitIdle(timeout: Duration): Boolean = lock.withLock {
        var remaining = timeout.toNanos()
        while (count > 0) {
            if (remaining <= 0) return false
            remaining = idle.awaitNanos(remaining)
        }
        true
    }
}
