// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

class UpstreamClientTest {

    @Test
    fun `a failed GET with extra headers logs neither the invoice path nor the exception carrying it`() {
        val records = CopyOnWriteArrayList<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(UpstreamClient::class.java.name)
        logger.addHandler(handler)
        try {
            // An invalid URI fails locally and includes the raw path in its exception message.
            val result = UpstreamClient().getWithHeaders(
                "http://localhost/receivables/invoice-opaque/invalid path",
                "party-1",
                emptyMap(),
            )
            assertThat(result.status).isEqualTo(502)
            val failure = records.single { it.message.startsWith("upstream GET with headers failed") }
            assertThat(failure.message).doesNotContain("invoice-opaque", "http://")
            assertThat(failure.thrown).isNull()
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test
    fun `an upstream failure log line keeps the route and drops every resource id`() {
        val url = "http://delegation.svc:8080/api/v1/delegations/mcp-connect/customer/connections/" +
            "c0ffee00-aaaa-4bbb-8ccc-16650a000001/activity?limit=20"
        assertThat(UpstreamClient.redactIds(url))
            .isEqualTo(
                "http://delegation.svc:8080/api/v1/delegations/mcp-connect/customer/connections/{id}/activity?limit=20",
            )
            .doesNotContain("c0ffee00")
    }

    @Test
    fun `PARTY_HEADER constant matches expected value`() {
        assertThat(UpstreamClient.PARTY_HEADER).isEqualTo("X-Customer-Party-Id")
    }

    /**
     * Regression guard for the [UpstreamClient.getRaw] binary-safety fix: the body must be read as a
     * [ByteArray] and handed to JAX-RS verbatim. The payload below is deliberately NOT valid UTF-8
     * (lone 0xFF/0x80/0xFE bytes), so the previous `BodyHandlers.ofString()` path would have decoded
     * it through the JVM default charset and re-encoded it — silently corrupting the bytes. Serving it
     * over a real (JDK) HTTP server exercises the actual read path end to end.
     */
    @Test
    fun `getRaw returns the upstream bytes unchanged for a binary body`() {
        // A minimal "PDF" whose bytes include sequences that are invalid UTF-8 and would be mangled
        // by a String round-trip (0xFF, 0xFE, 0x80, 0x00, 0xC3 0x28).
        val pdfBytes = byteArrayOf(
            0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x37, // "%PDF-1.7"
            0x0A, 0xFF.toByte(), 0xFE.toByte(), 0x00, 0x80.toByte(), 0xC3.toByte(), 0x28,
        )

        withServer(
            tokenResponse = """{"access_token":"test-token","expires_in":300}""",
            docBytes = pdfBytes,
            docContentType = "application/pdf",
        ) { client, baseUrl, _ ->
            val response = client.getRaw("$baseUrl/statements/s1/document", "party-1", "*/*")

            assertThat(response.status).isEqualTo(200)
            assertThat(response.mediaType.toString()).isEqualTo("application/pdf")
            // The entity must be the raw ByteArray, byte-for-byte identical to what the upstream sent.
            assertThat(response.entity).isInstanceOf(ByteArray::class.java)
            assertThat(response.entity as ByteArray).isEqualTo(pdfBytes)
        }
    }

    /** Text bodies (camt.053 XML, MT940) are unaffected by the ByteArray switch — verify round-trip. */
    @Test
    fun `getRaw preserves a text body and its content type`() {
        val xml = "<?xml version=\"1.0\"?><Document>statement</Document>"
        withServer(
            tokenResponse = """{"access_token":"test-token","expires_in":300}""",
            docBytes = xml.toByteArray(Charsets.UTF_8),
            docContentType = "application/xml",
        ) { client, baseUrl, _ ->
            val response = client.getRaw("$baseUrl/statements/s1/document", "party-1", "*/*")

            assertThat(response.status).isEqualTo(200)
            assertThat(response.mediaType.toString()).isEqualTo("application/xml")
            assertThat(String(response.entity as ByteArray, Charsets.UTF_8)).isEqualTo(xml)
        }
    }

    @Test
    fun `get sends the bearer token, party header and Accept json to the upstream`() {
        withServer { client, baseUrl, requests ->
            val response = client.get("$baseUrl/statements", "party-9")

            assertThat(response.status).isEqualTo(200)
            val req = requests.single { it.path == "/statements" }
            assertThat(req.method).isEqualTo("GET")
            assertThat(req.headers["authorization"]).isEqualTo("Bearer test-token")
            assertThat(req.headers["x-customer-party-id"]).isEqualTo("party-9")
            assertThat(req.headers["accept"]).isEqualTo("application/json")
        }
    }

    @Test
    fun `cold token acquisition shares bounded get deadline with the party request`() {
        withServer(tokenDelayMs = 800, serviceDelayMs = 1600, requestTimeoutMs = 8000) { client, baseUrl, requests ->
            val started = System.nanoTime()
            val response = client.get("$baseUrl/notifications", "party-9", 2000)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertThat(response.status).isEqualTo(502)
            assertThat(elapsedMs).isLessThan(2_500)
            assertThat(tokenHits.get()).isEqualTo(1)
            assertThat(requests.count { it.path == "/notifications" }).isEqualTo(1)
        }
    }

    @Test
    fun `expired token refresh cannot restart bounded get deadline`() {
        withServer(
            tokenResponse = """{"access_token":"test-token","expires_in":0}""",
            tokenDelayMs = 800,
            serviceDelayMs = 1600,
            requestTimeoutMs = 8000,
        ) { client, baseUrl, requests ->
            assertThat(client.get("$baseUrl/notifications", "party-9").status).isEqualTo(200)
            val started = System.nanoTime()
            val response = client.get("$baseUrl/notifications", "party-9", 2000)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertThat(response.status).isEqualTo(502)
            assertThat(elapsedMs).isLessThan(2_500)
            assertThat(tokenHits.get()).isEqualTo(2)
            assertThat(requests.count { it.path == "/notifications" }).isEqualTo(2)
        }
    }

    @Test
    fun `postAnonymous sends a generated Idempotency-Key and no party header`() {
        withServer { client, baseUrl, requests ->
            val response = client.postAnonymous("$baseUrl/parties", """{"name":"Jana"}""")

            assertThat(response.status).isEqualTo(200)
            val req = requests.single { it.path == "/parties" }
            assertThat(req.method).isEqualTo("POST")
            assertThat(req.body).isEqualTo("""{"name":"Jana"}""")
            assertThat(req.headers["idempotency-key"]).isNotBlank()
            assertThat(req.headers).doesNotContainKey("x-customer-party-id")
        }
    }

    @Test
    fun `patch sends no body with the party header`() {
        withServer { client, baseUrl, requests ->
            val response = client.patch("$baseUrl/notifications/1", "party-9")

            assertThat(response.status).isEqualTo(200)
            val req = requests.single { it.path == "/notifications/1" }
            assertThat(req.method).isEqualTo("PATCH")
            assertThat(req.body).isEmpty()
            assertThat(req.headers["x-customer-party-id"]).isEqualTo("party-9")
        }
    }

    @Test
    fun `put forwards the body with the party header`() {
        withServer { client, baseUrl, requests ->
            val response = client.put("$baseUrl/savings-goal", "party-9", """{"target":1000}""")

            assertThat(response.status).isEqualTo(200)
            val req = requests.single { it.path == "/savings-goal" }
            assertThat(req.method).isEqualTo("PUT")
            assertThat(req.body).isEqualTo("""{"target":1000}""")
        }
    }

    @Test
    fun `delete sends the party header and no body`() {
        withServer { client, baseUrl, requests ->
            val response = client.delete("$baseUrl/standing-orders/1", "party-9")

            assertThat(response.status).isEqualTo(200)
            val req = requests.single { it.path == "/standing-orders/1" }
            assertThat(req.method).isEqualTo("DELETE")
        }
    }

    @Test
    fun `post uses the caller-supplied Idempotency-Key when non-blank`() {
        withServer { client, baseUrl, requests ->
            client.post("$baseUrl/payments", "party-9", "{}", idempotencyKey = "client-key-1")

            val req = requests.single { it.path == "/payments" }
            assertThat(req.headers["idempotency-key"]).isEqualTo("client-key-1")
        }
    }

    @Test
    fun `post generates an Idempotency-Key when the caller supplies a blank one`() {
        withServer { client, baseUrl, requests ->
            client.post("$baseUrl/payments", "party-9", "{}", idempotencyKey = "   ")

            val req = requests.single { it.path == "/payments" }
            assertThat(req.headers["idempotency-key"]).isNotBlank().isNotEqualTo("   ")
        }
    }

    @Test
    fun `post preserves upstream idempotency replay evidence`() {
        withServer(
            responseHeaders = mapOf(UpstreamClient.IDEMPOTENCY_REPLAY_HEADER to "true"),
        ) { client, baseUrl, _ ->
            val response = client.post("$baseUrl/reservations", "party-9", "{}", "stable-key")

            assertThat(response.getHeaderString(UpstreamClient.IDEMPOTENCY_REPLAY_HEADER)).isEqualTo("true")
        }
    }

    @Test
    fun `postToServiceWithQuery keeps query delimiters and braces inside query values`() {
        withServer { client, baseUrl, requests ->
            val opaque = "https://untrusted.invalid/path?partyId=other#{template}"
            val response = client.postToServiceWithQuery(
                baseUrl,
                "/api/v1/game/levels/charles_bridge/completion",
                mapOf("partyId" to "party-9", "proof" to opaque),
                "party-9",
                "{}",
            )
            assertThat(response.status).isEqualTo(200)
            val request = requests.single()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.path).isEqualTo("/api/v1/game/levels/charles_bridge/completion")
            assertThat(request.headers["x-customer-party-id"]).isEqualTo("party-9")
            assertThat(request.body).isEqualTo("{}")
            val query = request.rawQuery!!.split('&').associate {
                val pair = it.split('=', limit = 2)
                URLDecoder.decode(pair[0], StandardCharsets.UTF_8) to URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
            }
            assertThat(query).containsExactlyInAnyOrderEntriesOf(mapOf("partyId" to "party-9", "proof" to opaque))
        }
    }

    @Test
    fun `postToServiceWithQuery with query rejects authority and path injection before fetching credentials`() {
        withServer { client, baseUrl, requests ->
            for ((base, path) in listOf(
                "https://untrusted.invalid" to "/completion",
                "$baseUrl@untrusted.invalid" to "/completion",
                baseUrl to "//untrusted.invalid/completion",
                baseUrl to "/completion?partyId=other",
                baseUrl to "/completion#fragment",
            )) {
                assertThat(
                    client.postToServiceWithQuery(base, path, mapOf("partyId" to "party-9"), "party-9", "{}").status,
                )
                    .isEqualTo(502)
            }
            assertThat(requests).isEmpty()
            assertThat(tokenHits.get()).isZero()
        }
    }

    @Test
    fun `postToServiceWithQuery with query does not follow a redirect to another authority`() {
        withServer(responseStatus = 302, responseHeaders = mapOf("Location" to "https://untrusted.invalid")) {
                client,
                baseUrl,
                requests,
            ->
            assertThat(
                client.postToServiceWithQuery(baseUrl, "/completion", mapOf("beta" to "true"), "party-9", "{}").status,
            )
                .isEqualTo(302)
            assertThat(requests).hasSize(1)
        }
    }

    @Test
    fun `structured GET preserves the customer and factoring audit headers and query`() {
        withServer { client, baseUrl, requests ->
            val response = client.getToServiceWithHeaders(
                baseUrl,
                "/api/v1/factoring/customer/receivables",
                mapOf("offset" to "20"),
                "party-9",
                mapOf("X-Factoring-Actor-Id" to "actor-7"),
            )
            assertThat(response.status).isEqualTo(200)
            val request = requests.single()
            assertThat(request.method).isEqualTo("GET")
            assertThat(request.path).isEqualTo("/api/v1/factoring/customer/receivables")
            assertThat(request.rawQuery).isEqualTo("offset=20")
            assertThat(request.headers["x-customer-party-id"]).isEqualTo("party-9")
            assertThat(request.headers["x-factoring-actor-id"]).isEqualTo("actor-7")
            assertThat(request.headers["authorization"]).isEqualTo("Bearer test-token")
            assertThat(request.headers["accept"]).isEqualTo("application/json")
        }
    }

    @Test
    fun `getToService preserves opaque cursor bytes and isolates query delimiters from authority`() {
        val cursors = listOf(
            "a b+c/%2F%25",
            "https://untrusted.invalid/a?partyId=other&cursor=x#fragment",
            "//untrusted.invalid/@target?x=y",
            "{template}\r\nX-Other: value",
            "příliš+žluťoučký",
        )
        withServer { client, baseUrl, requests ->
            for (cursor in cursors) {
                val response = client.getToService(
                    baseUrl,
                    "/api/v1/accounts",
                    linkedMapOf("partyId" to "party-9", "cursor" to cursor),
                    "party-9",
                )
                assertThat(response.status).isEqualTo(200)
                val request = requests.last()
                assertThat(request.path).isEqualTo("/api/v1/accounts")
                assertThat(request.headers["x-customer-party-id"]).isEqualTo("party-9")
                val query = request.rawQuery!!.split('&').associate {
                    val pair = it.split('=', limit = 2)
                    URLDecoder.decode(pair[0], StandardCharsets.UTF_8) to
                        URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
                }
                assertThat(query).containsExactlyInAnyOrderEntriesOf(mapOf("partyId" to "party-9", "cursor" to cursor))
            }
            assertThat(requests).hasSize(cursors.size)
        }
    }

    @Test
    fun `getToService refuses untrusted authorities and host-bearing paths before token acquisition`() {
        withServer { client, baseUrl, requests ->
            for ((base, path) in listOf(
                "http://untrusted.invalid" to "/api/v1/accounts",
                "$baseUrl@untrusted.invalid" to "/api/v1/accounts",
                baseUrl to "//untrusted.invalid/accounts",
                baseUrl to "/accounts?partyId=other",
            )) {
                assertThat(client.getToService(base, path, mapOf("cursor" to "opaque"), "party-9").status)
                    .isEqualTo(502)
            }
            assertThat(requests).isEmpty()
            assertThat(tokenHits.get()).isZero()
        }
    }

    @Test
    fun `getToService returns redirects without following their Location`() {
        withServer(
            responseStatus = 302,
            responseHeaders = mapOf("Location" to "http://untrusted.invalid/accounts"),
        ) { client, baseUrl, requests ->
            assertThat(client.getToService(baseUrl, "/api/v1/accounts", mapOf("cursor" to "opaque"), "party-9").status)
                .isEqualTo(302)
            assertThat(requests).hasSize(1)
        }
    }

    @Test
    fun `postToService keeps the path under the allowed service authority`() {
        withServer { client, baseUrl, requests ->
            val response = client.postToService(
                baseUrl,
                "/api/v1/business/invitations/token_123/claim",
                "party-9",
                "{}",
            )

            assertThat(response.status).isEqualTo(200)
            assertThat(requests.single().path).isEqualTo("/api/v1/business/invitations/token_123/claim")
        }
    }

    @Test
    fun `postToService rejects a network-path reference before making a request`() {
        withServer { client, baseUrl, requests ->
            val response = client.postToService(baseUrl, "//evil.example/steal", "party-9", "{}")

            assertThat(response.status).isEqualTo(502)
            assertThat(requests).isEmpty()
        }
    }

    @Test
    fun `postToService rejects a disallowed service authority before making a request`() {
        withServer { client, _, requests ->
            val response = client.postToService(
                "http://evil.example",
                "/api/v1/business/invitations/token_123/claim",
                "party-9",
                "{}",
            )

            assertThat(response.status).isEqualTo(502)
            assertThat(requests).isEmpty()
        }
    }

    @Test
    fun `post with extraHeaders forwards them and applies them after the standard headers`() {
        withServer { client, baseUrl, requests ->
            client.post(
                "$baseUrl/cards",
                "party-9",
                "{}",
                idempotencyKey = "key-1",
                extraHeaders = mapOf("X-Operator-Id" to "op-42"),
            )

            val req = requests.single { it.path == "/cards" }
            assertThat(req.headers["x-operator-id"]).isEqualTo("op-42")
            assertThat(req.headers["x-customer-party-id"]).isEqualTo("party-9")
        }
    }

    @Test
    fun `reuses the cached token across calls instead of re-authenticating every request`() {
        withServer { client, baseUrl, _ ->
            client.get("$baseUrl/a", "party-1")
            client.get("$baseUrl/b", "party-1")

            assertThat(tokenHits.get()).isEqualTo(1)
        }
    }

    @Test
    fun `re-authenticates once the cached token is within the expiry refresh buffer`() {
        withServer(tokenResponse = """{"access_token":"test-token","expires_in":1}""") { client, baseUrl, _ ->
            client.get("$baseUrl/a", "party-1")
            client.get("$baseUrl/b", "party-1")

            assertThat(tokenHits.get()).isEqualTo(2)
        }
    }

    @Test
    fun `rejects a disallowed host without making any network call and degrades to a 502`() {
        withServer { client, _, requests ->
            val response = client.get("http://evil.example.com/steal", "party-1")

            assertThat(response.status).isEqualTo(502)
            assertThat(response.entity as String).contains("upstream unavailable")
            assertThat(requests).isEmpty()
        }
    }

    @Test
    fun `degrades to a 502 JSON error when the upstream connection fails`() {
        withServer { client, _, _ ->
            // Nothing listens on this port on loopback — an allowed host per the SSRF allowlist,
            // but the connection itself fails, exercising the outer catch block rather than validatedUri.
            val response = client.get("http://127.0.0.1:1/unreachable", "party-1")

            assertThat(response.status).isEqualTo(502)
            assertThat(response.mediaType.toString()).isEqualTo("application/json")
            assertThat(response.entity as String).contains("upstream unavailable")
        }
    }

    // --- test harness ------------------------------------------------------------------

    data class CapturedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
        val rawQuery: String?,
    )

    private val tokenHits = AtomicInteger(0)

    /**
     * Spins up a throwaway JDK HTTP server (HTTP/1.1, no extra test deps) that answers the
     * client_credentials token fetch and echoes every other request into the captured-request
     * list handed to [block], and tears the server down afterwards.
     */
    private fun withServer(
        tokenResponse: String = """{"access_token":"test-token","expires_in":300}""",
        docBytes: ByteArray? = null,
        docContentType: String = "application/json",
        responseHeaders: Map<String, String> = emptyMap(),
        responseStatus: Int = 200,
        tokenDelayMs: Long = 0,
        serviceDelayMs: Long = 0,
        requestTimeoutMs: Long = 2000,
        block: (UpstreamClient, String, List<CapturedRequest>) -> Unit,
    ) {
        tokenHits.set(0)
        val requests = CopyOnWriteArrayList<CapturedRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/realms/openbank/protocol/openid-connect/token") { exchange ->
            tokenHits.incrementAndGet()
            if (tokenDelayMs > 0) Thread.sleep(tokenDelayMs)
            respond(exchange, 200, "application/json", tokenResponse.toByteArray(Charsets.UTF_8))
        }
        if (docBytes != null) {
            server.createContext("/statements") { exchange ->
                respond(exchange, 200, docContentType, docBytes)
            }
        }
        server.createContext("/") { exchange ->
            requests.add(
                CapturedRequest(
                    method = exchange.requestMethod,
                    path = exchange.requestURI.path,
                    headers = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.first() },
                    body = exchange.requestBody.readBytes().toString(Charsets.UTF_8),
                    rawQuery = exchange.requestURI.rawQuery,
                ),
            )
            if (serviceDelayMs > 0) Thread.sleep(serviceDelayMs)
            responseHeaders.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            respond(exchange, responseStatus, "application/json", "{}".toByteArray(Charsets.UTF_8))
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val client = UpstreamClient().apply {
                tlsConfigurationName = java.util.Optional.empty()
                tokenEndpointBase = "$baseUrl/realms/openbank"
                clientId = "openbank-edge"
                clientSecret = "test-secret"
                tlsTrustCertificateFile = java.util.Optional.empty()
                connectTimeoutMs = 2000
                this.requestTimeoutMs = requestTimeoutMs
            }
            block(client, baseUrl, requests)
        } finally {
            server.stop(0)
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, contentType: String, body: ByteArray) {
        exchange.responseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
}
