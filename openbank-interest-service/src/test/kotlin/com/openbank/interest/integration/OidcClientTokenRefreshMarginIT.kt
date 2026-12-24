// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.integration

import com.openbank.interest.infrastructure.client.ProductCatalogClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.oidc.client.runtime.OidcClientsConfig
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * #20421: a service token must be replaced before it expires, not after. This service's catalog poll
 * got one 401 per token lifetime because the token was reused up to its last second.
 *
 * The margin comes from libs-runtime (`OidcClientRefreshMarginCustomizer`), not from this service's
 * `application.yaml`. The test therefore boots the real application with the real OIDC client filter:
 * only that shows that Quarkus picks the shared default up for the default and the named client.
 */
@QuarkusTest
@TestProfile(OidcClientTokenRefreshMarginIT.Profile::class)
class OidcClientTokenRefreshMarginIT {
    @Inject
    @RestClient
    lateinit var catalog: ProductCatalogClient

    @Inject
    lateinit var oidcClients: OidcClientsConfig

    @Test
    fun `a call near expiry carries a fresh token while the old one is still valid`() {
        val first = tokenOnTheWire()
        assertThat(tokenOnTheWire()).describedAs("a token outside the margin is reused").isEqualTo(first)

        val deadline = System.nanoTime() + WAIT.toNanos()
        var current = first
        while (current == first && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            current = tokenOnTheWire()
        }

        assertThat(current)
            .describedAs("token sent %s after the first call, lifetime %d s", WAIT, LIFETIME_SECONDS)
            .isNotEqualTo(first)
    }

    @Test
    fun `the default and the named client both get the shared margin`() {
        listOf(OidcClientsConfig.DEFAULT_CLIENT_KEY, "ledger").forEach { client ->
            assertThat(oidcClients.namedClients().getValue(client).refreshTokenTimeSkew())
                .describedAs("client %s", client)
                .contains(Duration.ofSeconds(MARGIN_SECONDS))
        }
    }

    private fun tokenOnTheWire(): String {
        catalog.events(null, 1).await().atMost(Duration.ofSeconds(10))
        return checkNotNull(Stub.lastAuthorization) { "the catalog request carried no token" }
    }

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.flyway.migrate-at-start" to "false",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.discovery-enabled" to "false",
            "quarkus.oidc-client.token-path" to "/token",
            "quarkus.oidc-client.ledger.discovery-enabled" to "false",
            "quarkus.oidc-client.ledger.token-path" to "/token",
        )

        // Other tests in this module register database containers globally; this one needs only the stub.
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(QuarkusTestProfile.TestResourceEntry(Stub::class.java))
    }

    /** Issues a different token per request and records the one each catalog call carries. */
    class Stub : QuarkusTestResourceLifecycleManager {
        private lateinit var server: HttpServer
        private val issued = AtomicInteger()

        override fun start(): Map<String, String> {
            server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/token") {
                val token = "token-${issued.incrementAndGet()}"
                it.answer("""{"access_token":"$token","token_type":"Bearer","expires_in":$LIFETIME_SECONDS}""")
            }
            server.createContext("/api/v2/events") {
                // A system property, because the test class and this resource live in different classloaders.
                System.setProperty(AUTHORIZATION_PROPERTY, it.requestHeaders.getFirst("Authorization").orEmpty())
                it.answer("""{"items":[]}""")
            }
            server.start()
            val url = "http://${server.address.address.hostAddress}:${server.address.port}"
            return mapOf(
                "quarkus.oidc-client.auth-server-url" to url,
                "quarkus.oidc-client.ledger.auth-server-url" to url,
                "quarkus.rest-client.product-catalog.url" to url,
            )
        }

        override fun stop() {
            server.stop(0)
            System.clearProperty(AUTHORIZATION_PROPERTY)
        }

        private fun HttpExchange.answer(body: String) {
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(200, body.length.toLong())
            responseBody.use { it.write(body.toByteArray()) }
        }

        companion object {
            private const val AUTHORIZATION_PROPERTY = "openbank.test.catalog.authorization"

            val lastAuthorization: String?
                get() = System.getProperty(AUTHORIZATION_PROPERTY)?.takeIf { it.isNotEmpty() }
        }
    }

    private companion object {
        const val MARGIN_SECONDS = 30L

        // The margin is reached about 15 s after issue; WAIT ends long before the token expires, so without
        // the margin the same token is still being sent when the loop gives up.
        const val LIFETIME_SECONDS = 45
        const val POLL_MILLIS = 500L
        val WAIT: Duration = Duration.ofSeconds(25)
    }
}
