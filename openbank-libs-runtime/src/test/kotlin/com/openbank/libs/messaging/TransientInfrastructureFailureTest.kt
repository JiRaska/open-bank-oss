// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.messaging

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.UnknownServiceException

class TransientInfrastructureFailureTest {

    @Test
    fun `a closed reactive pool wrapped by Hibernate Reactive is transient`() {
        val pool = UnknownServiceException("ReactiveConnectionPool is closed")
        val wrapped = RuntimeException("HR000092: Unable to open a connection", pool)
        assertThat(TransientInfrastructureFailure.isTransient(wrapped)).isTrue()
        // Message alone, no typed cause — the shape the DLQ headers actually carried.
        assertThat(
            TransientInfrastructureFailure.isTransient(IllegalStateException("HR000092: Unable to open a connection")),
        ).isTrue()
    }

    @Test
    fun `a refused connection deep in the cause chain is transient`() {
        val deep = RuntimeException("flush failed", RuntimeException("io", ConnectException("refused")))
        assertThat(TransientInfrastructureFailure.isTransient(deep)).isTrue()
    }

    @Test
    fun `a poison record is NOT transient`() {
        assertThat(TransientInfrastructureFailure.isTransient(IllegalArgumentException("not JSON"))).isFalse()
        assertThat(
            TransientInfrastructureFailure.isTransient(IllegalStateException("eventId missing", NumberFormatException("x"))),
        ).isFalse()
    }

    @Test
    fun `a self-referencing cause chain terminates`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertThat(TransientInfrastructureFailure.isTransient(a)).isFalse()
    }
}
