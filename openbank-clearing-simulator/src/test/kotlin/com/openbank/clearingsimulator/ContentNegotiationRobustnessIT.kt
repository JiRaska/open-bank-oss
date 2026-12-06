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
 * The fix is [com.openbank.libs.web.MalformedAcceptHeaderSanitizer], which lives in openbank-libs-runtime
 * and auto-registers into every service; this service hosts the end-to-end proof because a library
 * module cannot run a `@QuarkusTest`. A raw `java.net.http` client is used deliberately — RestAssured
 * parses the response `Content-Type` and throws client-side when the server emits a broken one, which
 * masks the server status this test exists to read.
 *
 * It must hold on EVERY path: not only a matched resource (200/406) but the framework error responses
 * (routing 404, method-mismatch 405, secured 401) — the second half of #17597, which the original
 * JAX-RS `@PreMatching` filter did not cover (proven live on openbank-delegation-service 2026-12-01).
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

    // ── error-response paths (issue #17597, second half) ─────────────────────────────────────
    // The ORIGINAL fix only covered responses produced by a matched resource method (the 200/406
    // cases above). It was proven LIVE (openbank-delegation-service, 2026-12-01) that a malformed
    // Accept still yielded 500 on the framework error paths — a routing 404 and a method-mismatch
    // 405 — because those responses negotiate their media type off the raw request headers, which a
    // JAX-RS `@PreMatching` filter's `ctx.headers` mutation does not reach. These lock that in: a
    // malformed Accept must never be a 5xx on ANY path, matched or not.

    @Test
    fun `a routing 404 under a malformed Accept is 404, not 500`() {
        for (accept in listOf(";", "@@@", ",")) {
            val r = send("GET", "/api/v1/this-route-does-not-exist", mapOf("Accept" to accept))
            assertThat(r.statusCode())
                .describedAs("routing 404 with Accept: '%s' must not be a server error", accept)
                .isEqualTo(404)
        }
    }

    @Test
    fun `a method-mismatch 405 under a malformed Accept is 405, not 500`() {
        // /api/v1/info is GET + @PermitAll, so a POST to it is a clean 405 with no auth in the way —
        // isolating the error-response negotiation from authentication.
        for (accept in listOf(";", "@@@", ",")) {
            val r = send("POST", "/api/v1/info", mapOf("Accept" to accept), "{}")
            assertThat(r.statusCode())
                .describedAs("method-mismatch 405 with Accept: '%s' must not be a server error", accept)
                .isEqualTo(405)
        }
    }

    @Test
    fun `a secured route without credentials under a malformed Accept is never 5xx`() {
        // The auth-challenge response is also negotiated; it must not 500 on a broken Accept. The
        // exact status is environment-dependent (401/403), so assert only the defect property.
        val r = send("GET", "/api/v1/clearing/fi-credit-transfers/status/unknown-uetr", mapOf("Accept" to ";"))
        assertThat(r.statusCode())
            .describedAs("a secured route with a malformed Accept must not be a server error")
            .isLessThan(500)
    }
}
