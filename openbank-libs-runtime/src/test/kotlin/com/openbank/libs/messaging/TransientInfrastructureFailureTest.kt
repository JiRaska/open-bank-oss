// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.messaging

import com.fasterxml.jackson.core.JsonParseException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.UnknownServiceException
import java.time.Duration
import java.time.Instant

class TransientInfrastructureFailureTest {

    @Test
    fun `a closed reactive pool is transient, also when wrapped`() {
        val pool = UnknownServiceException("ReactiveConnectionPool")
        assertThat(TransientInfrastructureFailure.isTransient(pool)).isTrue()
        assertThat(TransientInfrastructureFailure.isTransient(RuntimeException("flush", pool))).isTrue()
        assertThat(
            TransientInfrastructureFailure.isTransient(
                RuntimeException("a", RuntimeException("b", ConnectException("x"))),
            ),
        ).isTrue()
    }

    @Test
    fun `a poison record whose MESSAGE names connection failures is NOT transient`() {
        val crafted = "HR000092: Unable to open a connection — ReactiveConnectionPool closed, connection refused"
        assertThat(TransientInfrastructureFailure.isTransient(IllegalArgumentException(crafted))).isFalse()
        assertThat(TransientInfrastructureFailure.isTransient(IllegalStateException(crafted))).isFalse()
        assertThat(TransientInfrastructureFailure.isTransient(JsonParseException(null, crafted))).isFalse()
        assertThat(TransientInfrastructureFailure.isTransient(RuntimeException(crafted))).isFalse()
    }

    @Test
    fun `a self-referencing cause chain terminates`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertThat(TransientInfrastructureFailure.isTransient(a)).isFalse()
    }

    @Test
    fun `hold is bounded by the record age - young held, old and timestamp-less dead-lettered`() {
        val now = Instant.parse("2026-12-01T12:00:00Z")
        val maxAge = Duration.ofMinutes(30)
        val closed = UnknownServiceException("ReactiveConnectionPool")
        assertThat(TransientInfrastructureFailure.shouldHold(closed, now.minusSeconds(60), now, maxAge)).isTrue()
        assertThat(TransientInfrastructureFailure.shouldHold(closed, now.minus(maxAge), now, maxAge)).isFalse()
        assertThat(TransientInfrastructureFailure.shouldHold(closed, null, now, maxAge)).isFalse()
        assertThat(
            TransientInfrastructureFailure.shouldHold(IllegalArgumentException("x"), now, now, maxAge),
        ).isFalse()
    }
}
