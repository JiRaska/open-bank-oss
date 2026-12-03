// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.consent.infrastructure.rest

import com.openbank.consent.domain.model.ConsentScope
import com.openbank.consent.infrastructure.rest.dto.ValidateConsentRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import kotlin.reflect.full.primaryConstructor

/**
 * Pins the published `POST /api/v1/consents/{id}/validate` request schema to the DTO the endpoint
 * actually deserialises (#16877). The spec used to publish a `scopes` array the service never read,
 * so the account check every MCP read depends on (`accountIban`) was absent from the contract the
 * client is reviewed against. Both directions fail here: a DTO field the spec omits, and a spec
 * property the DTO does not have.
 */
class ValidateConsentSpecDriftTest {

    @Suppress("UNCHECKED_CAST")
    private val requestSchema: Map<String, Any?> by lazy {
        // From the test classpath (src/main/resources), not a cwd-relative path.
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("openapi.yaml")) {
            "openapi.yaml not on the test classpath"
        }
        val spec = stream.use { Yaml().load<Map<String, Any?>>(it) }
        // Guard against another module's openapi.yaml shadowing this one on the classpath.
        check("/api/v1/consents/{id}/validate" in (spec["paths"] as Map<String, Any?>)) {
            "the openapi.yaml on the test classpath is not consent-service's"
        }
        val paths = spec.getValue("paths") as Map<String, Any?>
        val post = (paths.getValue("/api/v1/consents/{id}/validate") as Map<String, Any?>).getValue("post")
            as Map<String, Any?>
        val body = post.getValue("requestBody") as Map<String, Any?>
        val json = (body.getValue("content") as Map<String, Any?>).getValue("application/json") as Map<String, Any?>
        json.getValue("schema") as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private val properties: Map<String, Map<String, Any?>>
        get() = requestSchema.getValue("properties") as Map<String, Map<String, Any?>>

    private val dtoParams = ValidateConsentRequest::class.primaryConstructor!!.parameters

    @Test
    fun `the spec request properties are exactly the DTO fields`() {
        assertThat(properties.keys).containsExactlyInAnyOrderElementsOf(dtoParams.map { it.name })
    }

    @Test
    fun `required in the spec is exactly the non-nullable DTO fields`() {
        val nonNullable = dtoParams.filterNot { it.type.isMarkedNullable }.map { it.name }
        assertThat(requestSchema["required"] as List<*>).containsExactlyInAnyOrderElementsOf(nonNullable)
        dtoParams.filter { it.type.isMarkedNullable }.forEach {
            assertThat(properties.getValue(it.name!!)["nullable"]).describedAs(it.name).isEqualTo(true)
        }
    }

    @Test
    fun `requiredScope publishes every ConsentScope and nothing else`() {
        assertThat(properties.getValue("requiredScope")["enum"] as List<*>)
            .containsExactlyInAnyOrderElementsOf(ConsentScope.entries.map { it.name })
    }
}
