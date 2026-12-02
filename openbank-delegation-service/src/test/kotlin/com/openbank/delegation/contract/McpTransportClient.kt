// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * A TLS 1.3 client for [McpTransportGuardIT]/[McpTransportReportModeIT] that PRESENTS a named
 * client certificate (or none), built like the fleet's `ListenerMaterial.sslContext`.
 *
 * Not RestAssured: its `SSLConfig.keyStore` under `relaxedHTTPSValidation` did not put the client
 * certificate on the wire (a services-ci run saw every TLS call arrive with no peer certificate),
 * which made the pinned-identity test fail and the refusal tests pass for the wrong reason. A JDK
 * client with explicit key managers is the shape the fleet's mTLS ITs already prove works.
 */
internal object McpTransportClient {
    private val timeout: Duration = Duration.ofSeconds(TIMEOUT_SECONDS)

    data class Answer(val status: Int, val body: String)

    fun post(sslPort: Int, path: String, json: String, cert: String?): Answer =
        send(cert, HttpRequest.newBuilder(uri(sslPort, path)).POST(HttpRequest.BodyPublishers.ofString(json)))

    fun get(sslPort: Int, path: String, cert: String?): Answer =
        send(cert, HttpRequest.newBuilder(uri(sslPort, path)).GET())

    private fun uri(port: Int, path: String) = URI.create("https://localhost:$port$path")

    private fun send(cert: String?, builder: HttpRequest.Builder): Answer {
        val client = HttpClient.newBuilder().sslContext(context(cert)).connectTimeout(timeout).build()
        val request = builder.header("Content-Type", "application/json").timeout(timeout).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.body())
    }

    private fun context(cert: String?): SSLContext {
        val dir = Path.of(System.getProperty(McpTransportGuardIT.DIR))
        val password = McpTransportGuardIT.PASSWORD.toCharArray()
        fun load(name: String) = KeyStore.getInstance("PKCS12").apply {
            Files.newInputStream(dir.resolve("$name.p12")).use { load(it, password) }
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(
                KeyStore.getInstance("PKCS12").apply {
                    load(null, null)
                    setCertificateEntry("server", load("server").getCertificate("server"))
                },
            )
        }
        val keys = cert?.let {
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(load(it), password) }.keyManagers
        }
        return SSLContext.getInstance("TLSv1.3").apply { init(keys, trust.trustManagers, null) }
    }

    private const val TIMEOUT_SECONDS = 20L
}
