// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardissuance.infrastructure.crypto

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64
import java.util.Optional
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException

/**
 * #18710: the OpenBao leg of the DEK unwrapper against a REAL TLS listener (JDK HttpsServer, keytool
 * certificates). The trusted-CA case is the positive control: it reaches the login handler and gets a
 * token, so every rejection below is the TLS layer refusing, not the server being unreachable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenBaoTransitDekUnwrapperTlsTest {
    private lateinit var dir: Path
    private lateinit var trustedServer: HttpsServer
    private lateinit var wrongHostServer: HttpsServer
    private lateinit var trustedCa: Path
    private lateinit var wrongHostCa: Path
    private lateinit var otherCa: Path
    private lateinit var saToken: Path

    @BeforeAll
    fun start(@TempDir tempDir: Path) {
        dir = tempDir
        saToken = Files.writeString(dir.resolve("token"), "sa-jwt")
        val trusted = TlsFixtures.keypair(dir, "trusted", "localhost")
        trustedCa = TlsFixtures.exportPem(dir, "trusted", trusted)
        val wrongHost = TlsFixtures.keypair(dir, "wronghost", "openbao.elsewhere.invalid")
        wrongHostCa = TlsFixtures.exportPem(dir, "wronghost", wrongHost)
        otherCa = TlsFixtures.exportPem(dir, "other", TlsFixtures.keypair(dir, "other", "localhost"))
        trustedServer = TlsFixtures.loginServer(trusted)
        wrongHostServer = TlsFixtures.loginServer(wrongHost)
    }

    @AfterAll
    fun stop() {
        trustedServer.stop(0)
        wrongHostServer.stop(0)
    }

    @Test
    fun `the configured CA is trusted and login reaches OpenBao`() {
        assertThat(unwrapper(url(trustedServer), Optional.of(trustedCa.toString())).callLogin()).isEqualTo("tok")
    }

    @Test
    fun `a listener certificate not issued by the configured CA is refused`() {
        assertThatThrownBy { unwrapper(url(trustedServer), Optional.of(otherCa.toString())).callLogin() }
            .isInstanceOf(SSLHandshakeException::class.java)
    }

    @Test
    fun `a certificate from the configured CA for another hostname is refused`() {
        assertThatThrownBy { unwrapper(url(wrongHostServer), Optional.of(wrongHostCa.toString())).callLogin() }
            .isInstanceOf(SSLHandshakeException::class.java)
    }

    @Test
    fun `a configured but missing CA file fails the first call loudly`() {
        val absent = Optional.of(dir.resolve("absent.pem").toString())
        assertThatThrownBy { unwrapper(url(trustedServer), absent).callLogin() }
            .isInstanceOf(NoSuchFileException::class.java)
    }

    @Test
    fun `an http address is refused before anything is sent`() {
        assertThatThrownBy { unwrapper("http://localhost:${trustedServer.address.port}", Optional.empty()).callLogin() }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("https")
    }

    private fun url(server: HttpsServer) = "https://localhost:${server.address.port}"

    private fun unwrapper(addr: String, ca: Optional<String>) = ExposedUnwrapper(addr, ca, saToken.toString())

    private class ExposedUnwrapper(addr: String, ca: Optional<String>, token: String) :
        OpenBaoTransitDekUnwrapper(
            baoAddr = addr,
            baoCaFile = ca,
            role = "card-issuance-pan-dek",
            transitMount = "transit",
            kekName = "card-pan",
            saTokenPath = token,
            objectMapper = ObjectMapper(),
        ) {
        fun callLogin(): String = login()
    }
}

/** keytool-generated self-signed EC certificates and a stub OpenBao login endpoint behind TLS. */
internal object TlsFixtures {
    private const val PASSWORD = "test-only-store"
    private const val PEM_LINE = 64
    private const val HTTP_OK = 200

    fun keypair(dir: Path, alias: String, host: String): Path {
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

    fun exportPem(dir: Path, alias: String, store: Path): Path {
        val der = load(store).getCertificate(alias).encoded
        val pem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(PEM_LINE, "\n".toByteArray()).encodeToString(der) +
            "\n-----END CERTIFICATE-----\n"
        return Files.writeString(dir.resolve("$alias.pem"), pem)
    }

    fun loginServer(store: Path): HttpsServer {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(load(store), PASSWORD.toCharArray())
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        return HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(ctx)
            createContext("/v1/auth/kubernetes/login") { ex ->
                val body = """{"auth":{"client_token":"tok"}}""".toByteArray()
                ex.sendResponseHeaders(HTTP_OK, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
    }

    private fun load(store: Path) = KeyStore.getInstance("PKCS12").apply {
        Files.newInputStream(store).use { load(it, PASSWORD.toCharArray()) }
    }
}
