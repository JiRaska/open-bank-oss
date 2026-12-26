// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.ratelimit.RateLimiter
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

@QuarkusTest
@TestProfile(CustomerAudienceProfile::class)
@QuarkusTestResource(CustomerAudienceResource::class, restrictToAnnotatedClass = true)
class CustomerEdgeOidcAudienceIT {
    @ConfigProperty(name = "openbank.test.edge-audience-token")
    lateinit var validToken: String

    @ConfigProperty(name = "openbank.test.other-audience-token")
    lateinit var wrongToken: String

    @Test
    fun `same customer token with the wrong audience is rejected before the policy call`() {
        // The per-party quota is independent of the OIDC and OPA checks exercised here.
        val quota = mockk<RateLimiter> { every { isAllowed(any(), any()) } returns true }
        QuarkusMock.installMockForType(quota, RateLimiter::class.java)

        given().auth().oauth2(validToken).get(CAPABILITIES).then().statusCode(200)
            .body("schemaVersion", equalTo(1))
        assertThat(CustomerAudienceResource.actions).containsExactly(CAPABILITIES_ACTION)

        given().auth().oauth2(wrongToken).get(CAPABILITIES).then().statusCode(401)
        assertThat(CustomerAudienceResource.actions).containsExactly(CAPABILITIES_ACTION)

        // The real authorization client must also enforce the local sidecar's decision.
        CustomerAudienceResource.allow.set(false)
        given().auth().oauth2(validToken).get(CAPABILITIES).then().statusCode(403)
        assertThat(CustomerAudienceResource.actions).containsExactly(CAPABILITIES_ACTION, CAPABILITIES_ACTION)
    }

    @Test
    fun `a token the edge refuses does not close the public version policy`() {
        given().auth().oauth2(wrongToken).get("/customer/v1/app/version-policy").then().statusCode(200)
    }
}

class CustomerAudienceProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "openbank.test.real-opa-client" to "true",
        "authz.enforce" to "true",
        "quarkus.oidc.token.signature-algorithm" to "ES256",
        "quarkus.oidc.tenant-enabled" to "true",
        "quarkus.oidc.application-type" to "service",
        "quarkus.scheduler.enabled" to "false",
        "quarkus.devservices.enabled" to "false",
        "quarkus.redis.hosts" to "redis://127.0.0.1:1",
        "quarkus.otel.sdk.disabled" to "true",
        "kafka.bootstrap.servers" to "127.0.0.1:1",
    )
}

/** Minimal loopback OIDC issuer and OPA HTTP stand-in. The application uses its own JWT verifier and policy client. */
class CustomerAudienceResource : QuarkusTestResourceLifecycleManager {
    private val mapper = ObjectMapper()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private var server: HttpServer? = null

    override fun start(): Map<String, String> {
        val keys = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val publicKey = keys.public as ECPublicKey
        val fixture = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server = fixture
        val issuer = "http://127.0.0.1:${fixture.address.port}"
        val key = mapOf(
            "kty" to "EC",
            "crv" to "P-256",
            "use" to "sig",
            "kid" to KEY_ID,
            "alg" to "ES256",
            "x" to coordinate(publicKey.w.affineX.toByteArray()),
            "y" to coordinate(publicKey.w.affineY.toByteArray()),
        )
        fixture.createContext("/.well-known/openid-configuration") { exchange ->
            respond(exchange, mapOf("issuer" to issuer, "jwks_uri" to "$issuer/jwks"))
        }
        fixture.createContext("/jwks") { exchange ->
            respond(exchange, mapOf("keys" to listOf(key)))
        }
        fixture.createContext("/v1/data/openbank/rest/allow") { exchange ->
            val request = exchange.requestBody.use { mapper.readTree(it) }
            actions.add(request.path("input").path("action").asText())
            respond(exchange, mapOf("result" to allow.get()))
        }
        actions.clear()
        allow.set(true)
        fixture.start()

        val now = Instant.now().epochSecond
        val header = part(mapOf("alg" to "ES256", "kid" to KEY_ID, "typ" to "JWT"))
        val claims = mapOf(
            "iss" to issuer,
            "sub" to "fixture-customer",
            "azp" to "openbank-synthetic-retail",
            "scope" to "profile",
            "party_id" to "00000000-0000-4000-8000-0000000000a1",
            "realm_access" to mapOf("roles" to listOf("ROLE_CUSTOMER")),
            "iat" to now,
            "exp" to now + 600,
        )
        fun token(audience: String): String {
            val payload = part(claims + ("aud" to audience))
            val input = "$header.$payload"
            val signature = Signature.getInstance("SHA256withECDSAinP1363Format").apply {
                initSign(keys.private)
                update(input.toByteArray(Charsets.US_ASCII))
            }.sign()
            return "$input.${encoder.encodeToString(signature)}"
        }
        return mapOf(
            "quarkus.oidc.auth-server-url" to issuer,
            "quarkus.oidc.token.issuer" to issuer,
            "opa.url" to issuer,
            "openbank.test.edge-audience-token" to token("openbank-edge"),
            "openbank.test.other-audience-token" to token("openbank-other-audience"),
        )
    }

    override fun stop() {
        server?.stop(0)
    }

    private fun part(value: Map<String, Any>): String = encoder.encodeToString(mapper.writeValueAsBytes(value))

    private fun respond(exchange: HttpExchange, value: Map<String, Any>) {
        exchange.responseHeaders.set("Content-Type", "application/json")
        val response = mapper.writeValueAsBytes(value)
        exchange.sendResponseHeaders(200, response.size.toLong())
        exchange.responseBody.use { it.write(response) }
    }

    private fun coordinate(encoded: ByteArray): String {
        val output = ByteArray(32)
        val count = minOf(encoded.size, output.size)
        encoded.copyInto(output, output.size - count, encoded.size - count)
        return encoder.encodeToString(output)
    }

    companion object {
        private const val KEY_ID = "customer-audience-fixture"
        val actions = ConcurrentLinkedQueue<String>()
        val allow = AtomicBoolean(true)
    }
}

private const val CAPABILITIES = "/customer/v1/capabilities"
private const val CAPABILITIES_ACTION = "customer.capabilities.read"
