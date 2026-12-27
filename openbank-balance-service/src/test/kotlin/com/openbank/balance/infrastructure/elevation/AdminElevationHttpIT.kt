// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.elevation

import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.balance.it.PostgresRedpandaTestResource
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ADR-0406 slice 2 over real HTTP: proves the augmentor, the audit filter and the REST client are
 * wired into this application, which the mocked [AdminElevationGuardTest] cannot show. legal-process
 * is a stub whose answer depends only on the admin's `sub`; the caller always sends a spoofed
 * elevation header. Admitted requests reach the resource (409, unknown disbursement); refused ones never do.
 */
@QuarkusTest
@TestProfile(AdminElevationHttpIT.ElevationOn::class)
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@QuarkusTestResource(AdminElevationHttpIT.LegalProcessStub::class, restrictToAnnotatedClass = true)
class AdminElevationHttpIT {
    class ElevationOn : QuarkusTestProfile {
        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(BalanceElevationTestPdp::class.java)
        override fun getConfigOverrides() = mapOf(
            "openbank.authz.admin-elevation.enabled" to "true",
            "authz.enforce" to "true",
            "openbank.deployment-environment" to "sandbox",
        )
    }

    @BeforeEach
    fun clear() {
        stub("/clear")
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "live-admin"),
        ],
    )
    fun `a live elevation reaches the resource and is chained first with this service's own token`() {
        assertThat(act()).isEqualTo(409)
        assertThat(lookups()).containsExactly("LIVE Bearer machine-token live-admin")
        assertThat(uses()).singleElement().asString()
            .startsWith("USE Bearer machine-token /api/v1/internal/admin-elevations/$ELEVATION/uses ")
            .contains("\"method\":\"POST\"", "\"path\":\"/api/v1/balances/legal/disbursements/")
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "plain-admin"),
        ],
    )
    fun `an admin with no record is denied, whatever elevation header is sent`() {
        assertThat(act()).isEqualTo(403)
        assertThat(lookups()).hasSize(1)
        assertThat(uses()).isEmpty()
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "expired-admin"),
        ],
    )
    fun `an expired record is denied`() {
        assertThat(act()).isEqualTo(403)
        assertThat(lookups()).hasSize(1)
        assertThat(uses()).isEmpty()
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "swapped-admin"),
        ],
    )
    fun `a record belonging to another admin is denied`() {
        assertThat(act()).isEqualTo(403)
        assertThat(lookups()).hasSize(1)
        assertThat(uses()).isEmpty()
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "down-admin"),
        ],
    )
    fun `legal-process failing at verification is a denial`() {
        assertThat(act()).isEqualTo(403)
        assertThat(lookups()).hasSize(1)
        assertThat(uses()).isEmpty()
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "refused-admin"),
        ],
    )
    fun `a use legal-process refuses is a 403`() {
        assertThat(act()).isEqualTo(403)
        assertThat(uses()).hasSize(1)
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "unaudited-admin"),
        ],
    )
    fun `legal-process failing at audit is a 503, never an unaudited request`() {
        assertThat(act()).isEqualTo(503)
    }

    @Test
    @TestSecurity(
        user = "service-account-openbank-services",
        roles = ["ROLE_ADMIN"],
        augmentors = [AdminElevationAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "sub", value = "live-admin"),
        ],
    )
    fun `a machine is never elevated and legal-process is never asked`() {
        assertThat(act()).isEqualTo(403)
        assertThat(lookups()).isEmpty()
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "live-admin"),
        ],
    )
    fun `an elevated request refused by RolesAllowed before any filter is recorded too`() {
        // Requesting needs the supervisor role; this elevation holds approver only.
        assertThat(act("/api/v1/balances/legal/disbursements/{id}/void-requests")).isEqualTo(403)
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (uses().isEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
        assertThat(uses()).singleElement().asString().contains("/void-requests\"")
    }

    private fun act(path: String = "/api/v1/balances/legal/disbursements/{id}/void-approvals"): Int {
        val id = UUID.randomUUID().toString()
        return given().contentType("application/json")
            .header("Idempotency-Key", id)
            .header("X-Admin-Elevation-Id", "spoofed")
            .post(path.replace("{id}", id))
            .statusCode()
    }

    private fun uses(): List<String> = stub("/seen").lines().filter { it.startsWith("USE") }

    private fun lookups(): List<String> = stub("/seen").lines().filter { it.startsWith("LIVE") }

    private fun stub(path: String): String = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$STUB_PORT$path")).build(),
        HttpResponse.BodyHandlers.ofString(),
    ).body()

    /** Read over HTTP too, because a test resource may live in a different classloader. */
    class LegalProcessStub : QuarkusTestResourceLifecycleManager {
        private lateinit var http: HttpServer
        private val seen = CopyOnWriteArrayList<String>()

        override fun start(): Map<String, String> {
            http = HttpServer.create(InetSocketAddress("127.0.0.1", STUB_PORT), 0)
            http.createContext("/token") {
                it.reply(200, """{"access_token":"machine-token","token_type":"Bearer","expires_in":300}""")
            }
            http.createContext("/seen") { it.reply(200, seen.joinToString("\n")) }
            http.createContext("/clear") {
                seen.clear()
                it.reply(200, "")
            }
            http.createContext("/api/v1/internal/admin-elevations") { ex ->
                val bearer = ex.requestHeaders.getFirst("Authorization")
                val body = ex.requestBody.bufferedReader().use { it.readText() }
                if (ex.requestMethod == "GET") {
                    val subject = ex.requestURI.query.substringAfter("subject=")
                    seen += "LIVE $bearer $subject"
                    ex.live(subject)
                } else {
                    seen += "USE $bearer ${ex.requestURI.path} $body"
                    when {
                        "refused-admin" in body -> ex.reply(409, "")
                        "unaudited-admin" in body -> ex.reply(500, "")
                        else -> ex.reply(200, record("live-admin"))
                    }
                }
            }
            http.start()
            val base = "http://127.0.0.1:$STUB_PORT"
            return mapOf(
                "quarkus.rest-client.legal-process-service.url" to base,
                "quarkus.oidc-client.legal-elevation.auth-server-url" to base,
                "quarkus.oidc-client.legal-elevation.discovery-enabled" to "false",
                "quarkus.oidc-client.legal-elevation.token-path" to "/token",
                "quarkus.oidc-client.legal-elevation.credentials.secret" to "test-only",
            )
        }

        override fun stop() = http.stop(0)

        private fun HttpExchange.live(subject: String) = when (subject) {
            "live-admin", "refused-admin", "unaudited-admin" -> reply(200, record(subject))
            "expired-admin" -> reply(200, record(subject, Instant.now().minusSeconds(1)))
            "swapped-admin" -> reply(200, record("live-admin"))
            "down-admin" -> reply(500, "")
            else -> reply(404, "")
        }

        private fun record(subject: String, expiresAt: Instant = Instant.now().plusSeconds(600)) =
            """{"id":"$ELEVATION","subject":"$subject","roles":["ROLE_LEGAL_APPROVER"],""" +
                """"access":"WRITE","expiresAt":"$expiresAt"}"""

        private fun HttpExchange.reply(status: Int, body: String) {
            val bytes = body.toByteArray()
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            responseBody.use { if (bytes.isNotEmpty()) it.write(bytes) }
        }
    }

    private companion object {
        const val STUB_PORT = 18191
        const val ELEVATION = "e1e1e1e1-0000-4000-8000-000000000001"
    }
}


@Alternative
@ApplicationScoped
class BalanceElevationTestPdp : PolicyDecisionPoint {
    override suspend fun allow(query: AuthzQuery): AuthzDecision =
        AuthzDecision(allow = query.action.startsWith("balance.legal."), reason = "elevation-test")
}
