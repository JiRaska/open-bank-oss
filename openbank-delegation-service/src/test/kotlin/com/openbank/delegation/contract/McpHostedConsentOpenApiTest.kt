// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.delegation.contract

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

@QuarkusTest
@TestProfile(McpBalanceGrantProviderFixture.ConnectionBinding::class)
@QuarkusTestResource(PostgresTestResource::class)
class McpHostedConsentOpenApiTest {
    @ConfigProperty(name = "quarkus.http.test-port")
    lateinit var testPort: String

    @Test
    fun `activation rotation and receipt publish the same hosted profiles and preserve legacy reads`() {
        val contract = requireNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
            ObjectMapper().valueToTree<JsonNode>(Yaml().load<Any>(it))
        }
        val schemas = contract.at("/components/schemas")
        val activation = schemas.at("/McpConnectIssuerActivationV2/allOf/1/properties")
        val rotation = schemas.at("/McpConnectHostedRefreshRotationV2/properties")
        val lifetime = schemas.at("/McpConnectIssuerStateV2/properties/grantLifetime")
        for (properties in listOf(activation, rotation)) {
            assertThat(properties.at("/lifecycle/enum").map { it.asText() })
                .containsExactly("hosted_read_90d", "hosted_read_propose_90d")
        }
        // Response enum is frozen (ADR-0048: a new response enum value is breaking); the profile is additive.
        assertThat(lifetime.at("/properties/lifecycle/enum").map { it.asText() }).containsExactly("hosted_read_90d")
        assertThat(lifetime.at("/properties/consentProfile/enum").map { it.asText() })
            .containsExactly("hosted_read_90d", "hosted_read_propose_90d")
        assertThat(rotation.at("/lifecycle/default").asText()).isEqualTo("hosted_read_90d")
        for (properties in listOf(activation, lifetime.path("properties"))) {
            assertThat(properties.at("/idleTimeoutSeconds/enum").map { it.asLong() }).containsExactly(2_592_000L)
        }
        assertThat(lifetime.path("required").map { it.asText() })
            .containsExactly("lifecycle", "activatedAtEpochSecond", "expiresAtEpochSecond")
        assertThat(activation.at("/idleTimeoutSeconds/description").asText())
            .contains("Required with every new hosted lifecycle activation", "exactly 30 days")
    }

    @Test
    fun `proposal status contract binds an optional exact DPoP key`() {
        val contract = requireNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
            ObjectMapper().valueToTree<JsonNode>(Yaml().load<Any>(it))
        }
        val parameters = contract.at("/paths/~1api~1v1~1payment-proposals~1hosted~1{id}~1status/get/parameters")
        val key = parameters.single { it.path("name").asText() == "keyThumbprint" }
        assertThat(key.path("required").asBoolean()).isFalse()
        assertThat(key.at("/schema/pattern").asText()).isEqualTo("^[A-Za-z0-9_-]{43}$")
    }

    @Test
    fun `anonymous callers cannot activate or rotate hosted consent`() {
        assertIssuerResponses(401)
    }

    @Test
    @TestSecurity(user = "ordinary-api-caller", roles = ["ROLE_API"])
    fun `an authenticated API caller without the issuer identity cannot activate or rotate hosted consent`() {
        assertIssuerResponses(403)
    }

    private fun assertIssuerResponses(expected: Int) {
        val contract = requireNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
            ObjectMapper().valueToTree<JsonNode>(Yaml().load<Any>(it))
        }
        val base = "/api/v1/delegations/mcp-connect/requests-v2"
        val requestRef = "a".repeat(64)
        for (operation in listOf("$base/{requestRef}/activate", "$base/rotate-hosted-refresh")) {
            assertThat(contract.path("paths").path(operation).path("post").path("responses").has(expected.toString()))
                .describedAs("documented status %s on %s", expected, operation)
                .isTrue()
            given().port(testPort.toInt()).contentType(ContentType.JSON)
                .header("Idempotency-Key", requestRef)
                .post(operation.replace("{requestRef}", requestRef))
                .then().statusCode(expected)
        }
    }
}
