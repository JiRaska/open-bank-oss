// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.vertx.core.http.HttpServerRequest
import org.assertj.core.api.Assertions.assertThat
import org.jboss.resteasy.reactive.server.SimpleResourceInfo
import org.junit.jupiter.api.Test
import java.util.Optional

/**
 * Which operations [McpTransportGuard] guards. The resolution fails closed on the method NAME: an
 * unannotated overload that shares a name with an `@McpTransportOnly` method must not let a request
 * through, whichever overload the resource info's parameter types happen to match.
 */
class McpTransportGuardTest {

    /** The unannotated overload is declared FIRST, and its parameters are the ones the info reports. */
    class Overloaded {
        fun op(a: String): String = a

        @McpTransportOnly
        fun op(a: String, b: Int): String = a + b
    }

    class Unguarded {
        fun op(a: String): String = a
    }

    private val guard =
        McpTransportGuard("enforce", Optional.of("mcp-delegation-client.platform.test"), SimpleMeterRegistry())

    private fun info(cls: Class<*>, method: String = "op"): SimpleResourceInfo = mockk {
        every { resourceClass } returns cls
        every { methodName } returns method
        every { parameterTypes() } returns arrayOf(String::class.java)
    }

    private val plaintext: HttpServerRequest = mockk { every { isSSL } returns false }

    @Test
    fun `an unannotated overload that matches the reported parameters cannot skip the guard`() {
        val answer = guard.guard(info(Overloaded::class.java), plaintext)

        assertThat(answer).describedAs("a same-name @McpTransportOnly method makes the name MCP-only").isNotNull
        assertThat(answer!!.status).isEqualTo(FORBIDDEN)
    }

    @Test
    fun `an operation with no annotated method of that name passes through untouched`() {
        assertThat(guard.guard(info(Unguarded::class.java), plaintext)).isNull()
    }

    @Test
    fun `connection activity requires the MCP transport in enforce mode`() {
        val route = info(McpConnectionActivityIngestResource::class.java, "record")

        assertThat(guard.guard(route, plaintext)?.status).isEqualTo(FORBIDDEN)
    }

    private companion object {
        const val FORBIDDEN = 403
    }
}
