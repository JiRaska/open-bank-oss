// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.mcp.infrastructure.customer.McpClientAllowlist
import com.openbank.mcp.infrastructure.observability.McpCustomerClientAllowlist
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import kotlin.io.path.inputStream

class McpDeployedMetricClientsTest {
    private val manifests = Path.of("../openbank-infra/gitops/components/mcp")
    private val mapper = ObjectMapper()

    @Test
    fun `the shared deployment labels each enabled registered short client id`() {
        val deployment = manifests.resolve("mcp-service.yaml").inputStream().use { input ->
            Yaml().loadAll(input).map { mapper.valueToTree<JsonNode>(it) }
                .single { it.path("kind").asText() == "Deployment" }
        }
        val pod = deployment.at("/spec/template/spec")
        val container = pod["containers"].single { it["name"].asText() == "mcp-service" }
        val labels = container["env"].single { it["name"].asText() == "MCP_CUSTOMER_CLIENT_ALLOWLIST" }
            .get("value").asText().split(",")
        val config = manifests.resolve("mcp-shared-customer-allowlist.yaml").inputStream().use {
            mapper.valueToTree<JsonNode>(Yaml().load<Any>(it))
        }
        val volume = pod["volumes"].single { it["name"].asText() == "customer-site-allowlist" }
        assertThat(volume.at("/configMap/name").asText()).isEqualTo(config.at("/metadata/name").asText())

        val registered = McpClientAllowlist.parse(config.at("/data/allowlist.yaml").asText()).clients.values
        val enabledShortIds = registered.filter { it.enabled && it.clientId.matches(Regex("[a-z0-9-]{1,32}")) }
            .map { it.clientId }
        assertThat(labels).containsExactlyInAnyOrderElementsOf(enabledShortIds)
        val observed = McpCustomerClientAllowlist(labels)
        registered.forEach { client ->
            val expected = client.clientId.takeIf { it in enabledShortIds } ?: McpCustomerClientAllowlist.UNLISTED
            assertThat(observed.label(client.clientId)).isEqualTo(expected)
        }
    }
}
