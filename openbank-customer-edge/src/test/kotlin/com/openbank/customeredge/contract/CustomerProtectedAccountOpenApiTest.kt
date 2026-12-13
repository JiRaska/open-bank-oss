// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.contract

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.openbank.customeredge.infrastructure.rest.CustomerProtectedAccountResource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The published schema lists exactly the fields the edge projects — no more, no fewer. */
class CustomerProtectedAccountOpenApiTest {
    private val spec: JsonNode = ObjectMapper(YAMLFactory())
        .readTree(requireNotNull(javaClass.getResource("/openapi.yaml")).readText())

    @Test
    fun `both routes are published as GET only`() {
        listOf("/me/protected-account", "/me/protected-account/accounts/{accountId}").forEach { path ->
            val route = spec.path("paths").path(path)
            assertThat(route.fieldNames().asSequence().toList()).describedAs(path).containsExactly("get")
        }
        assertThat(
            spec.path("paths").path("/me/protected-account/accounts/{accountId}").path("get")
                .path("responses").has("404"),
        ).isTrue()
    }

    @Test
    fun `the schema equals the edge's projection`() {
        val props = spec.path("components").path("schemas").path("ProtectedAccountStatus").path("properties")
        val expected = listOf("protected", "status") + CustomerProtectedAccountResource.SCALAR_FIELDS +
            CustomerProtectedAccountResource.MONEY_FIELDS
        assertThat(props.fieldNames().asSequence().toList()).containsExactlyInAnyOrderElementsOf(expected)
        assertThat(props.has("requestId")).isFalse()
        assertThat(props.path("status").path("enum").map { it.asText() })
            .containsExactlyInAnyOrderElementsOf(
                CustomerProtectedAccountResource.CustomerProtectionStatus.entries.map { it.name },
            )
    }
}
