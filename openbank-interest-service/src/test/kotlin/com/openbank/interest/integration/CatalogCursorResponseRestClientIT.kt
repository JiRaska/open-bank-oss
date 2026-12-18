// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.interest.integration

import com.openbank.interest.infrastructure.client.ProductCatalogClient
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI

/**
 * Drives the REAL MicroProfile rest-client, with its registered providers, against a stub Catalog,
 * so the counter is proven on the wire path rather than with a mocked filter context. The stub is
 * mounted under a path prefix to prove a base URL with a prefix is still matched.
 */
@QuarkusTest
@TestProfile(CatalogCursorResponseRestClientIT.StubProfile::class)
class CatalogCursorResponseRestClientIT {
    @Inject
    lateinit var registry: MeterRegistry

    private lateinit var server: HttpServer

    @Volatile
    private var status = HTTP_OK

    @BeforeEach
    fun startStub() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("$PREFIX/api/v2/events") { exchange ->
            val body = if (status == HTTP_OK) """{"items":[]}""".toByteArray() else ByteArray(0)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
            if (body.isNotEmpty()) exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun stopStub() = server.stop(0)

    @Test
    fun `401 increments only status 401`() {
        val before = counts()
        poll(401)
        assertThat(counts()).isEqualTo(before.first + 1 to before.second)
    }

    @Test
    fun `403 increments only status 403`() {
        val before = counts()
        poll(403)
        assertThat(counts()).isEqualTo(before.first to before.second + 1)
    }

    @Test
    fun `200 changes neither series`() {
        val before = counts()
        status = HTTP_OK
        client(stubBase()).use { it.api.events(null, 1).await().indefinitely() }
        assertThat(counts()).isEqualTo(before)
    }

    @Test
    fun `a connection failure changes neither series`() {
        val before = counts()
        val closedPort = ServerSocket(0).use { it.localPort }
        client(URI.create("http://127.0.0.1:$closedPort$PREFIX")).use { c ->
            assertThatThrownBy { c.api.events(null, 1).await().indefinitely() }
        }
        assertThat(counts()).isEqualTo(before)
    }

    private fun poll(code: Int) {
        status = code
        client(stubBase()).use { c ->
            assertThatThrownBy { c.api.events(null, 1).await().indefinitely() }
        }
    }

    private fun stubBase() = URI.create("http://127.0.0.1:${server.address.port}$PREFIX")

    private fun counts(): Pair<Double, Double> =
        registry.get(METRIC).tag("status", "401").counter().count() to
            registry.get(METRIC).tag("status", "403").counter().count()

    private fun client(base: URI) = ClosableClient(
        QuarkusRestClientBuilder.newBuilder().baseUri(base).build(ProductCatalogClient::class.java),
    )

    private class ClosableClient(val api: ProductCatalogClient) : AutoCloseable {
        override fun close() = (api as AutoCloseable).close()
    }

    class StubProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.flyway.migrate-at-start" to "false",
        )
    }

    private companion object {
        const val METRIC = "openbank.interest.catalog.cursor.auth.responses"
        const val PREFIX = "/catalog-proxy"
        const val HTTP_OK = 200
    }
}
