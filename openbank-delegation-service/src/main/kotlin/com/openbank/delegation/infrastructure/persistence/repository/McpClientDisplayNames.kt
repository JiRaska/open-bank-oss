// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional

/**
 * The customer-facing display name of an MCP client, captured onto the connection when its grants
 * are created (#16650). Source: `openbank.delegation.mcp-client-display-names`, a list of
 * `<client_id>=<display name>` entries maintained beside the MCP client allowlist. Absent by
 * default, so an unnamed client shows `clientName: null` and the app falls back to the client id.
 *
 * Captured, not looked up at read time: a later rename must not relabel a connection the customer
 * already approved under the old name. `@Startup` because the parse is a BOOT gate: a lazy bean would
 * only fail at the first activation, long after the deploy went green.
 */
@Startup
@ApplicationScoped
class McpClientDisplayNames(
    @ConfigProperty(name = "openbank.delegation.mcp-client-display-names") configured: Optional<List<String>>,
) {
    private val names: Map<String, String> = parse(configured.orElse(emptyList()))

    fun of(clientId: String): String? = names[clientId]

    companion object {
        private const val MAX_NAME = 80
        private val CLIENT_ID = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
        private val NAME = Regex("^[\\p{L}\\p{N} .&'()-]{1,$MAX_NAME}$")

        fun parse(entries: List<String>): Map<String, String> = entries.filter { it.isNotBlank() }.associate { raw ->
            val client = raw.substringBefore('=', "").trim()
            val name = raw.substringAfter('=', "").trim()
            require(CLIENT_ID.matches(client) && NAME.matches(name)) {
                "openbank.delegation.mcp-client-display-names entry is not '<client_id>=<display name>'"
            }
            client to name
        }
    }
}
