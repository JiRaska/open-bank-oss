// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.provider.junitsupport.State
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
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

    /** Derived from the replay class's own `@State` handlers: renaming or dropping one fails here. */
    private val served: Set<String> = DelegationMcpConnectionPactFolderProviderVerificationTest::class.java
        .declaredMethods.flatMap { m -> m.getAnnotation(State::class.java)?.value?.toList().orEmpty() }.toSet()

    @Test
    fun `the replay class serves the connection states the fixture documents`() {
        assertThat(served).containsExactlyInAnyOrder(
            McpConnectionProviderFixture.STATE_WITH_ACTIVITY,
            McpConnectionProviderFixture.STATE_NOT_OWNED,
        )
    }

    @Test
    fun `every customer-edge MCP connection interaction is replayed by the connection provider class`() {
        val interactions = if (pact.isFile) ObjectMapper().readTree(pact).path("interactions").toList() else emptyList()
        val connection = interactions.filter { it.path("request").path("path").asText().startsWith(CONNECTIONS) }
        assumeTrue(
            connection.isNotEmpty(),
            "no customer-edge MCP connection interactions committed yet (#18013): the provider replay is NOT evidence",
        )
        connection.forEach { interaction ->
            val states = interaction.path("providerStates").values().map { it.path("name").asText() }
            assertThat(states).describedAs(interaction.path("description").asText()).isNotEmpty.allMatch {
                it in served
            }
        }
        // ADR-0279: the consumer must pin the negative case — another party's connection's ACTIVITY is a 404
        // (enumeration resistance), never a 403 that would confirm the connection exists.
        val notOwned = connection.filter { interaction ->
            interaction.path("request").path("path").asText().endsWith("/activity") &&
                interaction.path("providerStates").any {
                    it.path("name").asText() == McpConnectionProviderFixture.STATE_NOT_OWNED
                }
        }
        assertThat(notOwned).describedAs("an activity interaction under the not-owned state").isNotEmpty
        assertThat(notOwned.map { it.path("response").path("status").asInt() }).containsOnly(NOT_FOUND)
    }

    private companion object {
        const val NOT_FOUND = 404
        const val CONNECTIONS = "/api/v1/delegations/mcp-connect/customer/connections"
    }
}
