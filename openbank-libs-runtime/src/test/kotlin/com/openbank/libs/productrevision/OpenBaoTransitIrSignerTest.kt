// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.resilience.RetryDeadline
import com.openbank.libs.security.OpenBaoTokenSource
import com.openbank.libs.security.OpenBaoTransport
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Stub Transit: `sign` returns `vault:v1:<base64(input)>`, `verify` compares; rejects a wrong token with 403. */
class OpenBaoTransitIrSignerTest {

    private val mapper = ObjectMapper()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val forbidden = AtomicInteger(0)
    private var status = 200
    private var delayMs = 0L
    private val requests = mutableListOf<String>()

    @BeforeEach
    fun start() {
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        val body = mapper.readTree(ex.requestBody.readBytes())
        requests += "$path ${ex.requestHeaders.getFirst("X-Vault-Token")} $body"
        if (delayMs > 0) Thread.sleep(delayMs)
        if (ex.requestHeaders.getFirst("X-Vault-Token") != GOOD_TOKEN) {
            forbidden.incrementAndGet()
            return reply(ex, 403, """{"errors":["permission denied"]}""")
        }
        if (status != 200) return reply(ex, status, """{"errors":["boom"]}""")
        val input = body["input"].asText()
        when {
            path.endsWith("/sign/product-ir") -> reply(ex, 200, """{"data":{"signature":"vault:v1:$input"}}""")
            path.endsWith("/verify/product-ir") -> {
                val valid = body["signature"].asText() == "vault:v1:$input"
                reply(ex, 200, """{"data":{"valid":$valid}}""")
            }
            else -> reply(ex, 404, """{"errors":["no handler"]}""")
        }
    }

    private fun reply(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun transport(timeout: Duration = Duration.ofSeconds(5)) = OpenBaoTransport(
        URI.create("http://127.0.0.1:${server.address.port}/"),
        requestTimeout = timeout,
        allowInsecureHttpForTests = true,
    )

    private class Tokens(vararg tokens: String) : OpenBaoTokenSource {
        private val queue = ArrayDeque(tokens.toList())
        val invalidated = mutableListOf<String>()
        override fun token(): String = queue.firstOrNull() ?: error("no tokens left")
        override fun invalidate(rejected: String) {
            invalidated += rejected
            queue.removeFirst()
        }
    }

    private fun signer(tokens: OpenBaoTokenSource = Tokens(GOOD_TOKEN), timeout: Duration = Duration.ofSeconds(5)) =
        OpenBaoTransitIrSigner(transport(timeout), "product-ir", tokens)

    @Test
    fun `sign produces a transit signature over the identity envelope and verify accepts it`() {
        val s = signer()
        val sig = s.sign(ID)
        assertThat(sig.algorithm).isEqualTo(OpenBaoTransitIrSigner.ALGORITHM)
        assertThat(sig.keyId).isEqualTo("product-ir")
        assertThat(sig.signature).isEqualTo("vault:v1:" + Base64.getEncoder().encodeToString(ID.signingInput()))
        assertThat(requests.single()).contains("/v1/transit/sign/product-ir", "\"hash_algorithm\":\"sha2-256\"")
        assertThat(s.verify(ID, sig)).isTrue()
    }

    @Test
    fun `verify is false for another hash, key id or algorithm, and never calls Transit for a malformed signature`() {
        val s = signer()
        val sig = s.sign(ID)
        assertThat(s.verify(ID.copy(revisionHash = "b".repeat(64)), sig)).isFalse()
        requests.clear()
        assertThat(s.verify(ID, sig.copy(keyId = "other"))).isFalse()
        assertThat(s.verify(ID, sig.copy(algorithm = HmacIrSigner.ALGORITHM))).isFalse()
        assertThat(s.verify(ID, sig.copy(signature = "garbage"))).isFalse()
        assertThat(requests).isEmpty()
    }

    @Test
    fun `token refresh exhausting the deadline prevents a second Transit request`() {
        var tick = 0L
        val budget = Duration.ofSeconds(2)
        val tokens = object : OpenBaoTokenSource {
            var calls = 0
            override fun token(): String {
                if (++calls == 1) return "stale"
                tick += budget.toNanos()
                return GOOD_TOKEN
            }
        }
        val signer = signer(tokens)
        assertThatThrownBy {
            RetryDeadline.within(budget, { tick }) { signer.sign(ID) }
        }.isInstanceOf(IrSigningException::class.java).hasCauseInstanceOf(HttpTimeoutException::class.java)
        assertThat(tokens.calls).isEqualTo(2)
        assertThat(forbidden.get()).isEqualTo(1)
        assertThat(requests).hasSize(1)
    }

    @Test
    fun `a 403 invalidates the token and retries once, a second 403 fails closed`() {
        val tokens = Tokens("stale", GOOD_TOKEN)
        assertThat(signer(tokens).sign(ID).signature).startsWith("vault:v1:")
        assertThat(tokens.invalidated).containsExactly("stale")
        assertThat(forbidden.get()).isEqualTo(1)

        assertThatThrownBy { signer(Tokens("bad", "worse", "worst")).sign(ID) }
            .isInstanceOf(IrSigningException::class.java)
            .hasMessageContaining("HTTP 403")
    }

    @Test
    fun `a 5xx, a timeout and a verdict-less response are unavailability, not a false verdict`() {
        val s = signer()
        val sig = s.sign(ID)
        status = 500
        assertThatThrownBy {
            s.verify(ID, sig)
        }.isInstanceOf(IrSigningException::class.java).hasMessageContaining("HTTP 500")
        assertThatThrownBy { s.sign(ID) }.isInstanceOf(IrSigningException::class.java)
        status = 200
        delayMs = 400
        assertThatThrownBy { signer(timeout = Duration.ofMillis(50)).sign(ID) }
            .isInstanceOf(IrSigningException::class.java)
            .hasMessageContaining("HttpTimeoutException")
    }

    @Test
    fun `a signature for one revision does not verify for another revision of the same IR`() {
        val s = signer()
        val sig = s.sign(ID)
        assertThat(s.verify(ID.copy(revisionId = UUID.randomUUID()), sig)).isFalse()
        assertThat(s.verify(ID.copy(revisionNumber = 2), sig)).isFalse()
        assertThat(s.verify(ID.copy(productCode = "SAV-OTHER"), sig)).isFalse()
    }

    companion object {
        private const val GOOD_TOKEN = "s.good"
        private const val HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        private val ID =
            RevisionIdentity("SAV-FIXED", UUID.fromString("00000000-0000-0000-0000-0000000000a1"), 1, 1, HASH)
    }
}
