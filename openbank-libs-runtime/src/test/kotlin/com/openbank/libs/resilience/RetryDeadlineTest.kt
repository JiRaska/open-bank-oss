// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.resilience

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.net.http.HttpTimeoutException
import java.time.Duration

class RetryDeadlineTest {
    @Test
    fun `nested calls cannot extend the parent and expiry is scoped to the call`() {
        var tick = Long.MAX_VALUE - 3
        val now = { tick }
        assertThat(RetryDeadline.remaining()).isNull()
        assertThatThrownBy {
            RetryDeadline.within(Duration.ofNanos(10), now) {
                tick += 4 // System.nanoTime may wrap.
                RetryDeadline.within(Duration.ofSeconds(1), now) {
                    assertThat(RetryDeadline.remaining()).isEqualTo(Duration.ofNanos(6))
                }
                RetryDeadline.within(Duration.ofNanos(3), now) {
                    tick++
                    assertThat(RetryDeadline.remaining()).isEqualTo(Duration.ofNanos(2))
                }
                assertThat(RetryDeadline.remaining()).isEqualTo(Duration.ofNanos(5))
                tick += 5
                RetryDeadline.remaining()
            }
        }.isInstanceOf(HttpTimeoutException::class.java)
        assertThat(RetryDeadline.remaining()).isNull()
    }

    @Test
    fun `a non-positive deadline cannot start work`() {
        assertThatThrownBy { RetryDeadline.within(Duration.ZERO) { error("must not start") } }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
