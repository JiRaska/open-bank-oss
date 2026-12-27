// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.identity.BlindIndex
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
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Drives [OpenBaoTransitFieldProtector] against an in-process stub of the Transit HTTP API that
 * behaves like the real engine on the points the adapter relies on: ciphertexts are bound to key
 * name and associated_data, carry the key version, and rewrap moves them to the latest version.
 */
class OpenBaoTransitFieldProtectorTest {

    private class StubTransit {
        data class Sealed(val key: String, val plaintext: String, val aad: String?)

        val mapper = ObjectMapper()
        val sealed = ConcurrentHashMap<String, Sealed>()
        val latestVersion = ConcurrentHashMap<String, Int>()
        val requests = mutableListOf<Pair<String, String>>()

        @Volatile var forcedStatus: Int? = null

        @Volatile var forcedBody: String = """{"errors":["forced"]}"""

        @Volatile var delayMillis: Long = 0

        @Volatile var oversizedBytes: Int = 0
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/v1/transit/") { handle(it) }
            createContext("/bao/v1/transit/") { handle(it, prefix = 1) }
            start()
        }
        val uri: URI get() = URI.create("http://127.0.0.1:${server.address.port}")

        fun keys(vararg names: String) = names.forEach { latestVersion[it] = 1 }

        private fun seal(key: String, plaintext: String, aad: String?): String {
            val ct = "vault:v${latestVersion.getValue(key)}:" +
                Base64.getEncoder().encodeToString(ByteArray(24).also(SecureRandom()::nextBytes))
            sealed[ct] = Sealed(key, plaintext, aad)
            return ct
        }

        private fun handle(ex: HttpExchange, prefix: Int = 0) {
            val body = ex.requestBody.readAllBytes().decodeToString()
            synchronized(requests) { requests += ex.requestURI.path to body }
            if (delayMillis > 0) Thread.sleep(delayMillis)
            forcedStatus?.let { return reply(ex, it, forcedBody) }
            if (oversizedBytes > 0) return reply(ex, 200, "{\"data\":{\"x\":\"" + "a".repeat(oversizedBytes) + "\"}}")
            if (ex.requestHeaders.getFirst("X-Vault-Token") !=
                TOKEN
            ) {
                return reply(ex, 403, """{"errors":["permission denied"]}""")
            }
            val segments = ex.requestURI.path.split("/")
            val op = segments[3 + prefix]
            val key = segments[4 + prefix]
            if (!latestVersion.containsKey(key)) return reply(ex, 400, """{"errors":["encryption key not found"]}""")
            val json = mapper.readTree(body)
            val aad = json["associated_data"]?.asText()
            val out: Map<String, Any> = when (op) {
                "encrypt" -> mapOf(
                    "ciphertext" to seal(key, json["plaintext"].asText(), aad),
                    "key_version" to latestVersion.getValue(key),
                )
                "decrypt", "rewrap" -> {
                    val s = sealed[json["ciphertext"].asText()]
                    if (s == null || rejects(op, s, key, aad)) {
                        return reply(ex, 400, """{"errors":["cipher: message authentication failed"]}""")
                    }
                    if (op ==
                        "decrypt"
                    ) {
                        mapOf("plaintext" to s.plaintext)
                    } else {
                        mapOf(
                            "ciphertext" to seal(key, s.plaintext, aad),
                        )
                    }
                }
                else -> return reply(ex, 404, "{}")
            }
            reply(ex, 200, mapper.writeValueAsString(mapOf("data" to out)))
        }

        // Real OpenBao rewrap takes no associated_data: an AAD-bound ciphertext cannot be rewrapped
        // server-side (measured, see OpenBaoTransitFieldProtectorIT).
        private fun rejects(op: String, s: Sealed, key: String, aad: String?): Boolean = when {
            s.key != key -> true
            op == "rewrap" -> s.aad != null
            else -> s.aad != aad
        }

        private fun reply(ex: HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    private lateinit var stub: StubTransit

    @BeforeEach fun start() {
        stub = StubTransit().also { it.keys("pan", "other") }
    }

    @AfterEach fun stop() = stub.server.stop(0)

    private fun transport(uri: URI = stub.uri, timeout: Duration = Duration.ofSeconds(5)) =
        OpenBaoTransport(uri, requestTimeout = timeout, allowInsecureHttpForTests = true)

    private fun protector(key: String = "pan", timeout: Duration = Duration.ofSeconds(5), token: String = TOKEN) =
        OpenBaoTransitFieldProtector(transport(timeout = timeout), key, { token }, PEPPER)

    @Test fun `encrypt then decrypt round-trips and yields a vault v1 ciphertext`() {
        val ct = protector().encrypt(SECRET)
        assertThat(ct).startsWith("vault:v1:")
        assertThat(ct).doesNotContain(SECRET.decodeToString())
        assertThat(protector().decrypt(ct)).isEqualTo(SECRET)
    }

    @Test fun `only a refused decryption is reported as a rejected value`() {
        val ct = protector().encrypt(SECRET, "row:1".toByteArray())
        assertThatThrownBy { protector().decrypt(ct, "row:2".toByteArray()) }
            .isInstanceOf(DecryptionRejectedException::class.java)
        listOf(403, 429, 500, 503).forEach { status ->
            stub.forcedStatus = status
            assertThatThrownBy { protector().decrypt(ct, "row:2".toByteArray()) }
                .isExactlyInstanceOf(FieldProtectionException::class.java)
        }
        stub.forcedStatus = 400
        assertThatThrownBy { protector().encrypt(SECRET) }.isExactlyInstanceOf(FieldProtectionException::class.java)
    }

    @Test fun `missing keys and ambiguous 400 responses never count as rejected values`() {
        val ct = protector().encrypt(SECRET)
        assertThatThrownBy { protector("missing").decrypt(ct) }
            .isExactlyInstanceOf(FieldProtectionException::class.java)
        stub.forcedStatus = 400
        listOf(
            "upstream unavailable",
            """{"errors":["unknown"]}""",
            """{"errors":["cipher: message authentication failed","unknown"]}""",
            """{"errors":["cipher: message authentication failed"]} trailing""",
            """{"errors":["unknown"],"errors":["cipher: message authentication failed"]}""",
        ).forEach { response ->
            stub.forcedBody = response
            assertThatThrownBy { protector().decrypt(ct) }
                .isExactlyInstanceOf(FieldProtectionException::class.java)
                .hasMessage("Transit decrypt for key 'pan' failed: HTTP 400")
                .hasNoCause()
        }
    }

    @Test fun `key version survives rotation and rewrap moves the value to the latest version`() {
        val v1 = protector().encrypt(SECRET)
        stub.latestVersion["pan"] = 2
        assertThat(TransitCiphertext.parse(v1).keyVersion).isEqualTo(1)
        assertThat(protector().decrypt(v1)).isEqualTo(SECRET)
        val v2 = protector().rewrap(v1)
        assertThat(TransitCiphertext.parse(v2).keyVersion).isEqualTo(2)
        assertThat(protector().decrypt(v2)).isEqualTo(SECRET)
        assertThat(protector().encrypt(SECRET)).startsWith("vault:v2:")
    }

    @Test fun `a ciphertext sealed under one key does not decrypt under another`() {
        val ct = protector("pan").encrypt(SECRET)
        assertThatThrownBy { protector("other").decrypt(ct) }
            .isInstanceOf(FieldProtectionException::class.java)
            .hasMessageContaining("HTTP 400")
    }

    @Test fun `associated data is bound - a different or missing aad fails`() {
        val ct = protector().encrypt(SECRET, "card:1".toByteArray())
        assertThat(protector().decrypt(ct, "card:1".toByteArray())).isEqualTo(SECRET)
        assertThatThrownBy {
            protector().decrypt(ct, "card:2".toByteArray())
        }.isInstanceOf(FieldProtectionException::class.java)
        assertThatThrownBy { protector().decrypt(ct) }.isInstanceOf(FieldProtectionException::class.java)
        val sent = stub.requests.first { it.first.endsWith("/encrypt/pan") }.second
        assertThat(ObjectMapper().readTree(sent)["associated_data"].asText())
            .isEqualTo(Base64.getEncoder().encodeToString("card:1".toByteArray()))
    }

    @Test fun `a slow Transit times out and fails closed`() {
        stub.delayMillis = 1_500
        assertThatThrownBy { protector(timeout = Duration.ofMillis(200)).encrypt(SECRET) }
            .isInstanceOf(FieldProtectionException::class.java)
            .hasCauseInstanceOf(HttpTimeoutException::class.java)
    }

    @Test fun `5xx fails closed on every operation and never echoes the input`() {
        val ct = protector().encrypt(SECRET)
        stub.forcedStatus = 503
        listOf<() -> Any>({
            protector().encrypt(SECRET)
        }, { protector().decrypt(ct) }, { protector().rewrap(ct) }).forEach { op ->
            assertThatThrownBy { op() }
                .isInstanceOf(FieldProtectionException::class.java)
                .hasMessageContaining("HTTP 503")
                .satisfies({ assertThat(it.message).doesNotContain(ct, TOKEN, SECRET.decodeToString(), SECRET_B64) })
        }
    }

    @Test fun `a rejected token fails closed`() {
        assertThatThrownBy { protector(token = "wrong").encrypt(SECRET) }
            .isInstanceOf(FieldProtectionException::class.java).hasMessageContaining("HTTP 403")
    }

    @Test fun `unreachable Transit fails closed`() {
        val dead = stub.uri
        stub.server.stop(0)
        assertThatThrownBy { OpenBaoTransitFieldProtector(transport(dead), "pan", { TOKEN }, PEPPER).encrypt(SECRET) }
            .isInstanceOf(FieldProtectionException::class.java)
    }

    @Test fun `malformed ciphertext is rejected before any network call and not echoed`() {
        assertThatThrownBy { protector().decrypt("plaintext-4111111111111111") }
            .isInstanceOf(FieldProtectionException::class.java)
            .satisfies({ assertThat(it.message).doesNotContain("4111") })
        assertThat(stub.requests).isEmpty()
    }

    @Test fun `tokenize is the ADR-0189 blind index, deterministic and pepper-bound`() {
        assertThat(protector().tokenize("4111111111111111")).isEqualTo(BlindIndex.compute(PEPPER, "4111111111111111"))
        assertThat(
            OpenBaoTransitFieldProtector(transport(), "pan", {
                TOKEN
            }, "other".toByteArray()).tokenize("4111111111111111"),
        )
            .isNotEqualTo(protector().tokenize("4111111111111111"))
        assertThat(stub.requests).isEmpty()
    }

    @Test fun `key name cannot inject a path`() {
        assertThatThrownBy { OpenBaoTransitFieldProtector(transport(), "../sys", { TOKEN }, PEPPER) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test fun `plain http is refused unless the test-only opt-out is set`() {
        assertThatThrownBy { OpenBaoTransport(stub.uri) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("https")
        assertThatThrownBy { OpenBaoTransport(URI.create("ftp://bao.example")) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(OpenBaoTransport(URI.create("https://bao.example:8200")).uri("v1/x").toString())
            .isEqualTo("https://bao.example:8200/v1/x")
    }

    @Test fun `a path prefix on the OpenBao address is preserved`() {
        val prefixed = OpenBaoTransport(
            URI.create("${stub.uri}/bao"),
            requestTimeout = Duration.ofSeconds(5),
            allowInsecureHttpForTests = true,
        )
        val p = OpenBaoTransitFieldProtector(prefixed, "pan", { TOKEN }, PEPPER)
        assertThat(p.decrypt(p.encrypt(SECRET))).isEqualTo(SECRET)
        assertThat(stub.requests.map { it.first }).allMatch { it.startsWith("/bao/v1/transit/") }
    }

    @Test fun `an oversized response fails closed instead of being buffered`() {
        stub.oversizedBytes = OpenBaoTransport.MAX_RESPONSE_BYTES + 1
        assertThatThrownBy { protector().encrypt(SECRET) }
            .isInstanceOf(FieldProtectionException::class.java)
            .hasRootCauseInstanceOf(ResponseTooLargeException::class.java)
    }

    @Test fun `a 403 invalidates the token and retries exactly once`() {
        val handed = mutableListOf<String>()
        val invalidated = mutableListOf<String>()
        val source = object : OpenBaoTokenSource {
            override fun token(): String = (if (handed.isEmpty()) "stale" else TOKEN).also { handed += it }

            override fun invalidate(rejected: String) {
                invalidated += rejected
            }
        }
        val p = OpenBaoTransitFieldProtector(transport(), "pan", source, PEPPER)
        assertThat(p.decrypt(p.encrypt(SECRET))).isEqualTo(SECRET)
        assertThat(invalidated).containsExactly("stale")

        val alwaysBad = object : OpenBaoTokenSource {
            var calls = 0

            override fun token(): String = "bad".also { calls++ }
        }
        assertThatThrownBy { OpenBaoTransitFieldProtector(transport(), "pan", alwaysBad, PEPPER).encrypt(SECRET) }
            .isInstanceOf(FieldProtectionException::class.java).hasMessageContaining("HTTP 403")
        assertThat(alwaysBad.calls).isEqualTo(2)
    }

    @Test fun `rewrap with associated data re-encrypts instead of calling server rewrap`() {
        val ct = protector().encrypt(SECRET, "card:1".toByteArray())
        stub.latestVersion["pan"] = 2
        val v2 = protector().rewrap(ct, "card:1".toByteArray())
        assertThat(TransitCiphertext.parse(v2).keyVersion).isEqualTo(2)
        assertThat(protector().decrypt(v2, "card:1".toByteArray())).isEqualTo(SECRET)
        assertThat(stub.requests.map { it.first }).noneMatch { it.contains("/rewrap/") }
    }

    @Test fun `domain-separated tokens differ per field and are stable`() {
        val p = protector()
        assertThat(p.tokenize("4111", "pan")).isEqualTo(p.tokenize("4111", "pan"))
        assertThat(p.tokenize("4111", "pan")).isNotEqualTo(p.tokenize("4111", "iban"))
        assertThat(p.tokenize("4111", "pan")).isNotEqualTo(p.tokenize("4111"))
    }

    @Test fun `the in-memory AES adapter is not shipped in libs-runtime`() {
        assertThatThrownBy { Class.forName("com.openbank.libs.security.LocalAesGcmFieldProtector") }
            .isInstanceOf(ClassNotFoundException::class.java)
    }

    private companion object {
        const val TOKEN = "s.test-token"
        val PEPPER = "test-pepper".toByteArray()
        val SECRET = "4111111111111111".toByteArray()
        val SECRET_B64: String = Base64.getEncoder().encodeToString(SECRET)
    }
}
