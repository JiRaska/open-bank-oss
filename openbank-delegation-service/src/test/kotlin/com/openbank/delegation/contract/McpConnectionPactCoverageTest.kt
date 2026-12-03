// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Keeps [DelegationMcpConnectionPactFolderProviderVerificationTest] honest about what it proved.
 *
 * That class uses `@IgnoreNoPactsToVerify`, so with no customer-edge MCP connection interaction in
 * `pacts/` it verifies NOTHING and still reads green. Failing hard on zero would turn this PR red
 * until the consumer PR (#18013) lands, so the chosen mechanism is an explicit SKIP here: the JUnit
 * report says, in its own skip count, that the provider replay is not evidence yet. Once the
 * interactions exist this test runs and fails if any of them would fall through every provider
 * class — an MCP connection path whose provider state the connection class does not serve.
 */
class McpConnectionPactCoverageTest {

    private val pact = File("../pacts/openbank-customer-edge-openbank-delegation-service.json")

    @Test
    fun `every customer-edge MCP connection interaction is replayed by the connection provider class`() {
        val interactions = if (pact.isFile) ObjectMapper().readTree(pact).path("interactions").toList() else emptyList()
        val connection = interactions.filter {
            it.path("request").path("path").asText().startsWith("/api/v1/delegations/mcp-connect/customer/connections")
        }
        assumeTrue(
            connection.isNotEmpty(),
            "no customer-edge MCP connection interactions committed yet (#18013): the provider replay is NOT evidence",
        )
        val served =
            setOf(McpConnectionProviderFixture.STATE_WITH_ACTIVITY, McpConnectionProviderFixture.STATE_NOT_OWNED)
        connection.forEach { interaction ->
            val states = interaction.path("providerStates").map { it.path("name").asText() }
            assertThat(states).describedAs(interaction.path("description").asText()).isNotEmpty.allMatch {
                it in served
            }
        }
    }

    private companion object {
        const val NOT_FOUND = 404
    }
}
