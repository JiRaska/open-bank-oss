// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.web

import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MultivaluedHashMap
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Unit coverage of the sanitise DECISION (issue #17597). The end-to-end proof that the mutation is
 * seen by content negotiation — i.e. that the 500 is actually gone — lives in a `@QuarkusTest`
 * (openbank-clearing-simulator's `ContentNegotiationRobustnessIT`), which a library module cannot host.
 */
class MalformedAcceptHeaderFilterTest {

    private val filter = MalformedAcceptHeaderFilter()

    private fun run(vararg acceptLines: String): MultivaluedHashMap<String, String> {
        val headers = MultivaluedHashMap<String, String>()
        acceptLines.forEach { headers.add(HttpHeaders.ACCEPT, it) }
        val ctx = mockk<ContainerRequestContext>()
        every { ctx.headers } returns headers
        filter.filter(ctx)
        return headers
    }

    @Test
    fun `a wholly-unparseable Accept is removed so it reads as absent`() {
        for (garbage in listOf(";", "@@@", "/", "application")) {
            assertThat(run(garbage).containsKey(HttpHeaders.ACCEPT))
                .describedAs("Accept: '%s' must be dropped", garbage)
                .isFalse()
        }
    }

    @Test
    fun `an Accept carrying no media range at all is removed`() {
        assertThat(run(",").containsKey(HttpHeaders.ACCEPT)).isFalse()
        assertThat(run("").containsKey(HttpHeaders.ACCEPT)).isFalse()
    }

    @Test
    fun `an all-valid Accept is left exactly as sent`() {
        val headers = run("application/json")
        assertThat(headers[HttpHeaders.ACCEPT]).containsExactly("application/json")
    }

    @Test
    fun `a mixed Accept keeps only the parseable ranges`() {
        val headers = run("application/json, ;")
        assertThat(headers[HttpHeaders.ACCEPT]).containsExactly("application/json")
    }

    @Test
    fun `a valid but unsatisfiable type is preserved for the server to answer 406`() {
        val headers = run("application/pdf")
        assertThat(headers[HttpHeaders.ACCEPT]).containsExactly("application/pdf")
    }

    @Test
    fun `no Accept header is a no-op`() {
        val headers = run()
        assertThat(headers.containsKey(HttpHeaders.ACCEPT)).isFalse()
    }
}
