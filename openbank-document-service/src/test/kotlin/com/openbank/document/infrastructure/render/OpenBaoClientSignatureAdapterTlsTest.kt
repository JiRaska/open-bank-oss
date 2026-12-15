// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.render

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * #18710: the OpenBao leg of the client-signature adapter against a REAL TLS listener. The adapter
 * reports only the failing exception's TYPE (never its message), so each case asserts that type in the
 * fail-closed error, and [loginHits] proves whether the TLS handshake let the request reach the server.
 * The trusted-CA case is the positive control: login is reached and the failure is the stub's 403 on issue.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenBaoClientSignatureAdapterTlsTest {
    private lateinit var dir: Path
    private lateinit var trustedServer: HttpsServer
    private lateinit var wrongHostServer: HttpsServer
    private lateinit var trustedCa: Path
    private lateinit var wrongHostCa: Path
    private lateinit var otherCa: Path
    private lateinit var saToken: Path
    private val loginHits = AtomicInteger()

    @BeforeAll
    fun start(@TempDir tempDir: Path) {
        dir = tempDir
        saToken = Files.writeString(dir.resolve("token"), "sa-jwt")
        val trusted = keypair("trusted", "localhost")
        trustedCa = exportPem("trusted", trusted)
        val wrongHost = keypair("wronghost", "openbao.elsewhere.invalid")
        wrongHostCa = exportPem("wronghost", wrongHost)
        otherCa = exportPem("other", keypair("other", "localhost"))
        trustedServer = server(trusted)
        wrongHostServer = server(wrongHost)
    }

    @AfterAll
    fun stop() {
        trustedServer.stop(0)
        wrongHostServer.stop(0)
    }

    @Test
    fun `the configured CA is trusted and the request reaches OpenBao`() {
        val before = loginHits.get()
        assertThatThrownBy { sign(url(trustedServer), Optional.of(trustedCa.toString())) }
            .hasMessageContaining("(IllegalStateException)")
        assertThat(loginHits.get()).isEqualTo(before + 1)
    }

    @Test
    fun `a listener certificate not issued by the configured CA is refused`() {
        val before = loginHits.get()
        assertThatThrownBy { sign(url(trustedServer), Optional.of(otherCa.toString())) }
            .hasMessageContaining("(SSLHandshakeException)")
        assertThat(loginHits.get()).isEqualTo(before)
    }

    @Test
    fun `a certificate from the configured CA for another hostname is refused`() {
        val before = loginHits.get()
        assertThatThrownBy { sign(url(wrongHostServer), Optional.of(wrongHostCa.toString())) }
            .hasMessageContaining("(SSLHandshakeException)")
        assertThat(loginHits.get()).isEqualTo(before)
    }

    @Test
    fun `a configured but missing CA file fails the signing call loudly`() {
        assertThatThrownBy { sign(url(trustedServer), Optional.of(dir.resolve("absent.pem").toString())) }
            .hasMessageContaining("(NoSuchFileException)")
    }

    @Test
    fun `an http address is refused before anything is sent`() {
        val before = loginHits.get()
        assertThatThrownBy { sign("http://localhost:${trustedServer.address.port}", Optional.empty()) }
            .hasMessageContaining("(IllegalArgumentException)")
        assertThat(loginHits.get()).isEqualTo(before)
    }

    private fun sign(addr: String, ca: Optional<String>): ByteArray = runBlocking {
        OpenBaoClientSignatureAdapter(
            baoAddr = addr,
            baoCaFile = ca,
            role = "document-service-signing",
            issuePath = "pki-document-signing/issue/client-signing",
            saTokenPath = saToken.toString(),
            ttl = "300s",
            requireTrustedIssuer = true,
            objectMapper = ObjectMapper(),
            partyLookupPort = mockk(relaxed = true),
            clock = Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC),
        ).signAsClient(blankPdf(), "party-42")
    }

    private fun url(server: HttpsServer) = "https://localhost:${server.address.port}"

    private fun server(store: Path): HttpsServer {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(load(store), PASSWORD.toCharArray())
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        return HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(ctx)
            createContext("/v1/auth/kubernetes/login") { ex ->
                loginHits.incrementAndGet()
                val body = """{"auth":{"client_token":"tok"}}""".toByteArray()
                ex.sendResponseHeaders(HTTP_OK, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/v1/pki-document-signing/issue/client-signing") { ex ->
                ex.sendResponseHeaders(HTTP_FORBIDDEN, -1)
                ex.close()
            }
            start()
        }
    }

    private fun keypair(alias: String, host: String): Path {
        val out = dir.resolve("$alias.p12")
        val bin = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val proc = ProcessBuilder(
            bin, "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$host", "-ext", "SAN=dns:$host", "-validity", "2",
            "-storetype", "PKCS12", "-keystore", out.toString(), "-storepass", PASSWORD,
        ).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "keytool failed: $output" }
        return out
    }

    private fun exportPem(alias: String, store: Path): Path {
        val der = load(store).getCertificate(alias).encoded
        val pem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(PEM_LINE, "\n".toByteArray()).encodeToString(der) +
            "\n-----END CERTIFICATE-----\n"
        return Files.writeString(dir.resolve("$alias.pem"), pem)
    }

    private fun load(store: Path) = KeyStore.getInstance("PKCS12").apply {
        Files.newInputStream(store).use { load(it, PASSWORD.toCharArray()) }
    }

    private fun blankPdf(): ByteArray = PDDocument().use { document ->
        document.addPage(PDPage())
        ByteArrayOutputStream().also { document.save(it) }.toByteArray()
    }

    private companion object {
        const val PASSWORD = "test-only-store"
        const val PEM_LINE = 64
        const val HTTP_OK = 200
        const val HTTP_FORBIDDEN = 403
    }
}
