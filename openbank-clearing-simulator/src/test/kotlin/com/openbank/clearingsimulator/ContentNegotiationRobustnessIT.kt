// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.clearingsimulator

import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * Fleet regression for issue #17597: a malformed content-negotiation header must never yield 5xx.
 *
 * The fix is [com.openbank.libs.web.MalformedAcceptHeaderFilter], which lives in openbank-libs-runtime
 * and auto-registers into every service; this service hosts the end-to-end proof because a library
 * module cannot run a `@QuarkusTest`. A raw `java.net.http` client is used deliberately — RestAssured
 * parses the response `Content-Type` and throws client-side when the server emits a broken one, which
 * masks the server status this test exists to read.
 */
@QuarkusTest
class ContentNegotiationRobustnessIT {

    @TestHTTPResource("")
    lateinit var base: java.net.URL

    private val http: HttpClient = HttpClient.newHttpClient()

    private fun send(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: String? = null,
    ): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI.create(base.toString().trimEnd('/') + path))
        headers.forEach { (k, v) -> b.header(k, v) }
        when (method) {
            "POST" -> b.POST(HttpRequest.BodyPublishers.ofString(body ?: ""))
            else -> b.GET()
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `wholly-unparseable Accept is treated as absent, not 500`() {
        // Pre-fix both answered 500 (IllegalArgumentException in response serialisation).
        for (accept in listOf(";", "@@@", ",", "/", "application")) {
            val r = send("GET", "/api/v1/info", mapOf("Accept" to accept))
            assertThat(r.statusCode())
                .describedAs("Accept: '%s' must not be a server error", accept)
                .isEqualTo(200)
            assertThat(r.body()).contains("openbank-clearing-simulator")
        }
    }

    @Test
    fun `Accept with at least one valid range still serves`() {
        val r = send("GET", "/api/v1/info", mapOf("Accept" to "application/json, ;"))
        assertThat(r.statusCode()).isEqualTo(200)
    }

    @Test
    fun `a valid but unsatisfiable Accept still negotiates to 406`() {
        // The filter must NOT turn a legitimate preference into a 2xx: /api/v1/info produces JSON only.
        val r = send("GET", "/api/v1/info", mapOf("Accept" to "application/pdf"))
        assertThat(r.statusCode()).isEqualTo(406)
    }

    @Test
    fun `a normal Accept is unaffected`() {
        val r = send("GET", "/api/v1/info", mapOf("Accept" to "application/json"))
        assertThat(r.statusCode()).isEqualTo(200)
        assertThat(r.body()).contains("openbank-clearing-simulator")
    }

    @Test
    fun `a malformed Content-Type is already a clean 415, not 500`() {
        // Locks in behaviour the filter deliberately does not touch (Content-Type parsing already
        // answers 415 via the shared WebApplicationExceptionMapper).
        val r =
            send("POST", "/api/v1/clearing/returns", mapOf("Content-Type" to ";", "Accept" to "application/json"), "{}")
        assertThat(r.statusCode()).isEqualTo(415)
    }
}
