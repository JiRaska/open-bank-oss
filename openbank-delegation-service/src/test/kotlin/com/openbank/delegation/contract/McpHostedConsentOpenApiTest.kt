// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.delegation.contract

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

class McpHostedConsentOpenApiTest {
    @Test
    fun `activation rotation and receipt publish the same hosted profiles and preserve legacy reads`() {
        val contract = requireNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
            ObjectMapper().valueToTree<JsonNode>(Yaml().load<Any>(it))
        }
        val schemas = contract.at("/components/schemas")
        val activation = schemas.at("/McpConnectIssuerActivationV2/allOf/1/properties")
        val rotation = schemas.at("/McpConnectHostedRefreshRotationV2/properties")
        val lifetime = schemas.at("/McpConnectIssuerStateV2/properties/grantLifetime")
        for (properties in listOf(activation, rotation, lifetime.path("properties"))) {
            assertThat(properties.at("/lifecycle/enum").map { it.asText() })
                .containsExactly("hosted_read_90d", "hosted_read_propose_90d")
        }
        assertThat(rotation.at("/lifecycle/default").asText()).isEqualTo("hosted_read_90d")
        for (properties in listOf(activation, lifetime.path("properties"))) {
            assertThat(properties.at("/idleTimeoutSeconds/enum").map { it.asLong() }).containsExactly(2_592_000L)
        }
        assertThat(lifetime.path("required").map { it.asText() })
            .containsExactly("lifecycle", "activatedAtEpochSecond", "expiresAtEpochSecond")
    }
}
