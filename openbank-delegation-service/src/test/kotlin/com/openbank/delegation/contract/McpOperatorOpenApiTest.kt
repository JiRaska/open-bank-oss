// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.contract

import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.delegation.infrastructure.rest.McpOperatorResource
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.dataformat.yaml.YAMLFactory

/**
 * ADR-0384 D4: the published operator contract and the served resource are the same set of
 * (method, path) pairs, derived from both sides — a route added or renamed on either side fails.
 */
class McpOperatorOpenApiTest {
    private val spec = ObjectMapper(YAMLFactory()).readTree(requireNotNull(javaClass.getResource("/openapi.yaml")))

    @Test
    fun `every served operator route is published and every published one is served`() {
        val base = McpOperatorResource::class.java.getAnnotation(Path::class.java).value
        val served = McpOperatorResource::class.java.declaredMethods.mapNotNull { m ->
            val verb = when {
                m.isAnnotationPresent(GET::class.java) -> "get"
                m.isAnnotationPresent(POST::class.java) -> "post"
                else -> return@mapNotNull null
            }
            verb to base + (m.getAnnotation(Path::class.java)?.value?.let { "/$it".replace("//", "/") } ?: "")
        }.toSet()
        val published = spec["paths"].fields().asSequence()
            .filter { it.key.startsWith(base) }
            .flatMap { (path, item) -> item.properties().map { it.key }.asSequence().map { it to path } }
            .toSet()

        assertThat(served).hasSize(10)
        assertThat(published).isEqualTo(served)
    }

    @Test
    fun `the published reason codes are exactly the closed domain set`() {
        val published = spec["components"]["schemas"]["McpOperatorReasonCode"]["enum"].values().map {
            it.asText()
        }.toSet()
        assertThat(published).isEqualTo(McpOperatorReasonCode.entries.map { it.name }.toSet())
    }

    @Test
    fun `the contract states the refusals - a self-decision and a non-human caller are 403`() {
        val decision = spec["paths"]["/api/v1/delegations/mcp-operator/action-approvals/{approvalId}/decision"]["post"]
        assertThat(decision["responses"]["403"]["description"].asText()).contains("checker is the maker")
        val close = spec["paths"]["/api/v1/delegations/mcp-operator/breakglass-reviews/{reviewId}/close"]["post"]
        assertThat(close["responses"]["403"]["description"].asText()).contains("suspending operator")
        val connections = spec["paths"]["/api/v1/delegations/mcp-operator/connections"]["get"]
        assertThat(connections["parameters"].single()["schema"]["format"].asText()).isEqualTo("uuid")
    }

    @Test
    fun `hosted create and status publish the kill switch as 409 CLIENT_SUSPENDED`() {
        val create = spec["paths"]["/api/v1/payment-proposals/hosted"]["post"]
        val status = spec["paths"]["/api/v1/payment-proposals/hosted/{id}/status"]["get"]
        listOf(create, status).forEach { operation ->
            assertThat(operation["responses"]["409"]["description"].asText()).contains("CLIENT_SUSPENDED")
        }
    }
}
