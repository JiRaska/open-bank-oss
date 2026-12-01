// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import java.util.Optional
import kotlin.io.path.inputStream

class McpGrantProjectionConfigurationTest {
    @Test
    fun `refuses an unsafe or unbounded client label set`() {
        val domainMetrics = mockk<DomainMetrics>(relaxed = true)
        val invalid = listOf(List(26) { "client-$it" }, listOf("private/customer"), listOf("unlisted"))
        invalid.forEach { labels ->
            assertThatIllegalArgumentException().isThrownBy {
                McpGrantProjectionJob(mockk(), SimpleMeterRegistry(), domainMetrics, Optional.of(labels))
            }
        }
    }

    @Test
    fun `deployed labels name exactly the enabled short IDs in the sandbox admission list`() {
        val deploymentFile = Path.of("../openbank-infra/gitops/components/delegation/delegation-service.yaml")
        val allowlistFile = Path.of("../openbank-infra/gitops/components/mcp/mcp-shared-customer-allowlist.yaml")
        val mapper = ObjectMapper()
        val deployment = deploymentFile.inputStream().use { input ->
            Yaml().loadAll(input).map { mapper.valueToTree<JsonNode>(it) }
                .single { it.path("kind").asText() == "Deployment" }
        }
        val container = deployment.at("/spec/template/spec/containers")
            .single { it["name"].asText() == "delegation-service" }
        val labels = container["env"].single { it["name"].asText() == "OPENBANK_DELEGATION_MCP_METRIC_CLIENTS" }
            .get("value").asText()

        val allowlist = allowlistFile.inputStream().use { input ->
            val config = mapper.valueToTree<JsonNode>(Yaml().load<Any>(input))
            mapper.valueToTree<JsonNode>(Yaml().load<Any>(config.at("/data/allowlist.yaml").asText()))
        }
        val shortId = Regex("[a-z0-9-]{1,32}")
        val registered = allowlist["clients"].filter { it["enabled"].asBoolean() }
            .map { it["client_id"].asText() }.filter(shortId::matches)
        assertThat(labels.split(",")).containsExactlyInAnyOrderElementsOf(registered)
    }
}
