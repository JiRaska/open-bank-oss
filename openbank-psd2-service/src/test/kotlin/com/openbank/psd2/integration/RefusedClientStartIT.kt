// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID

/**
 * The service starts and is ready while Keycloak refuses a token to its own client `openbank-psd2`
 * from the first moment, so the client can be enabled after the rollout. Reads that need the token
 * answer 503 and never reach the services that own the data.
 */
@QuarkusTest
@TestProfile(Psd2MissingHeaderStatusIT.AuthzOffProfile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_it")],
)
@QuarkusTestResource(value = RefusedClientStartIT.RefusingUpstreams::class, restrictToAnnotatedClass = true)
class RefusedClientStartIT {

    @Test
    fun `the service is ready without a token of its own client and its reads answer 503`() {
        given().get("/q/health/ready").then().statusCode(200)
        assertThat("token.refused" in STATE).describedAs("a token was requested before the first read").isFalse()

        given()
            .header("X-TPP-ID", AisRealUpstreamIT.TPP)
            .header("Consent-ID", AisRealUpstreamIT.OWN)
            .header("X-Request-ID", "${UUID.randomUUID()}")
            .get("/v1/accounts/${AisRealUpstreamIT.ACCOUNT}/balances")
            .then().statusCode(503)

        assertThat("token.refused" in STATE).describedAs("the read asked for a token").isTrue()
        assertThat("data.read" in AisRealUpstreamIT.STATE).describedAs("a read without a token went out").isFalse()
        given().get("/q/health/ready").then().statusCode(200)
    }

    /** The upstreams of [AisRealUpstreamIT]; the token endpoint of the named client `m2m` refuses. */
    class RefusingUpstreams : AisRealUpstreamIT.Upstreams() {
        private var keycloak: HttpServer? = null

        override fun start(): Map<String, String> {
            STATE.clear()
            AisRealUpstreamIT.STATE.clear()
            val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val realm = "http://127.0.0.1:${http.address.port}/realms/openbank"
            http.createContext("/") { exchange ->
                exchange.requestBody.readAllBytes()
                val discovery = exchange.requestURI.path.endsWith("/.well-known/openid-configuration")
                if (!discovery) STATE["token.refused"] = "true"
                val body = if (discovery) {
                    """{"issuer":"$realm","token_endpoint":"$realm/token"}"""
                } else {
                    """{"error":"unauthorized_client"}"""
                }.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (discovery) 200 else 401, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            http.start()
            keycloak = http
            return super.start() + mapOf("quarkus.oidc-client.m2m.auth-server-url" to realm)
        }

        override fun stop() {
            keycloak?.stop(0)
            super.stop()
        }
    }

    private companion object {
        val STATE = JvmTestState("refused-client")
    }
}
