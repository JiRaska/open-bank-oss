// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.resilience

import java.net.http.HttpTimeoutException
import java.time.Duration

/**
 * One monotonic budget for synchronous HTTP attempts and any nested login on this call stack.
 * ScopedValue restores the prior deadline on return or failure. Never carry it across suspension.
 */
internal object RetryDeadline {
    private class Budget(val limit: Duration, val nanos: () -> Long) {
        private val start = nanos()

        fun remaining(): Duration {
            val left = limit.minusNanos(nanos() - start)
            if (left.isNegative || left.isZero) throw HttpTimeoutException("HTTP retry deadline exceeded")
            return left
        }
    }

    private val current = ScopedValue.newInstance<Budget>()

    fun remaining(): Duration? = if (current.isBound) current.get().remaining() else null

    fun <T> within(limit: Duration, nanos: () -> Long = System::nanoTime, call: () -> T): T {
        require(limit.isPositive) { "HTTP retry timeout must be positive" }
        val parent = remaining()
        if (parent != null && parent <= limit) return call()
        return ScopedValue.where(current, Budget(limit, nanos)).call<T, Exception> { call() }
    }
}
