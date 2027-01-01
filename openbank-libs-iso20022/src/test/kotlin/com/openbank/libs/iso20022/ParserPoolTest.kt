// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ParserPoolTest {
    @Test
    @Timeout(30)
    fun `concurrent callers never share a lease or wait for an idle slot`() {
        val created = AtomicInteger()
        val pool = ParserPool(2) { created.incrementAndGet() }
        val barrier = CyclicBarrier(4)
        Executors.newFixedThreadPool(4).use { workers ->
            val calls = (1..4).map {
                Callable {
                    var lease = 0
                    pool.use { value ->
                        lease = value
                        barrier.await(10, TimeUnit.SECONDS)
                    }
                    lease
                }
            }
            assertThat(workers.invokeAll(calls).map { it.get() }).doesNotHaveDuplicates()
        }
        // Three simultaneous leases after the burst need exactly one new parser.
        pool.use {
            pool.use {
                pool.use { assertThat(created.get()).isEqualTo(5) }
            }
        }
    }

    @Test
    fun `factory and parser errors leave no broken parser in the pool`() {
        var attempts = 0
        val pool = ParserPool(1) {
            attempts++
            check(attempts > 1)
            attempts
        }
        assertThatThrownBy { pool.use {} }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { pool.use { error("bad document") } }.hasMessage("bad document")
        repeat(2) { pool.use { assertThat(it).isEqualTo(3) } }
    }
}
