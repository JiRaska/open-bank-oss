// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Bound idle retention only. Never wait for a busy parser or retry a contested slot.
 * Each successful checkout transfers exclusive ownership. A failed operation skips
 * recycling so a partially consumed document cannot affect another caller.
 */
internal class ParserPool<T : Any>(capacity: Int = DEFAULT_CAPACITY, private val create: () -> T) {
    private val idle = AtomicReferenceArray<T?>(capacity)

    inline fun use(block: (T) -> Unit) {
        val parser = acquire()
        block(parser)
        recycle(parser)
    }

    private fun acquire(): T {
        for (i in 0 until idle.length()) {
            val parser = idle.get(i) ?: continue
            if (idle.compareAndSet(i, parser, null)) return parser
        }
        return create()
    }

    private fun recycle(parser: T) {
        for (i in 0 until idle.length()) {
            if (idle.get(i) == null && idle.compareAndSet(i, null, parser)) return
        }
    }

    private companion object {
        const val DEFAULT_CAPACITY = 8
    }
}
