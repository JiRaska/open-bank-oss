// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.messaging

import com.fasterxml.jackson.core.JsonParseException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.UnknownServiceException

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
    fun `the hold budget is bounded - past the cap the record must be dead-lettered`() {
        val budget = TransientInfrastructureFailure.HoldBudget(maxHolds = 2)
        assertThat(budget.tryHold("t/0/7")).isTrue()
        assertThat(budget.tryHold("t/0/7")).isTrue()
        assertThat(budget.tryHold("t/0/7")).isFalse()
        // Other records keep their own budget.
        assertThat(budget.tryHold("t/0/8")).isTrue()
    }
}
