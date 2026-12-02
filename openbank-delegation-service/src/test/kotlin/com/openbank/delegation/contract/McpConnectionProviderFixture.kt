// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import org.eclipse.microprofile.config.ConfigProvider
import java.sql.DriverManager
import java.util.UUID

/**
 * Provider states for customer-edge's MCP connection interactions (#16650), shared by the folder
 * twin and the customer-edge broker twin. The consumer pact must send [PARTY] in
 * `X-Customer-Party-Id` and [CONNECTION] in the path:
 *  - [STATE_WITH_ACTIVITY]: the connection is [PARTY]'s, named [CLIENT_NAME], last used at
 *    [LAST_USED_EPOCH_SECOND], with exactly one activity entry ([TOOL] / [CAPABILITY] / `ALLOWED`,
 *    occurred at [LAST_USED_EPOCH_SECOND]).
 *  - [STATE_NOT_OWNED]: [CONNECTION] belongs to another party, so [PARTY] gets 404.
 */
object McpConnectionProviderFixture {
    fun seed(owner: UUID) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            "openbank",
            "openbank_secret",
        ).use { c ->
            clear(c)
            c.prepareStatement(
                """
                insert into mcp_connect_requests
                    (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                     challenge_id, context_sha256, code_binding_ref, staged_at, refresh_family_ref,
                     connection_id, activated_at, grant_valid_until, client_name, last_used_at)
                values (?, ?, ?, ?, '127.0.0.1', 'https://mcp.test/customer/mcp', array['openid'],
                        now() + interval '1 minute', gen_random_uuid(), ?, ?, now() - interval '1 minute', ?, ?,
                        now() - interval '30 seconds', now() + interval '1 day', ?, to_timestamp(?))
                """.trimIndent(),
            ).use { s ->
                s.setString(1, REF)
                s.setObject(2, owner)
                s.setString(3, CLIENT)
                s.setString(4, JKT)
                s.setString(5, "a".repeat(64))
                s.setString(6, "b".repeat(64))
                s.setString(7, "f".repeat(64))
                s.setObject(8, CONNECTION)
                s.setString(9, CLIENT_NAME)
                s.setLong(10, LAST_USED_EPOCH_SECOND)
                s.executeUpdate()
            }
            seedChildren(c)
        }
    }

    private fun clear(c: java.sql.Connection) {
        c.prepareStatement(
            "delete from mcp_connection_activity where connection_id = ?",
        ).use {
            it.setObject(1, CONNECTION)
            it.executeUpdate()
        }
        c.prepareStatement(
            "delete from mcp_connect_selected_accounts where request_ref = ?",
        ).use {
            it.setString(1, REF)
            it.executeUpdate()
        }
        c.prepareStatement("delete from mcp_connect_requests where request_ref = ?")
            .use {
                it.setString(1, REF)
                it.executeUpdate()
            }
    }

    private fun seedChildren(c: java.sql.Connection) {
        c.prepareStatement(
            """
            insert into mcp_connect_selected_accounts (request_ref, account_id, capabilities, synthetic)
            values (?, ?, array['ACCOUNT_READ_BALANCES'], false)
            """.trimIndent(),
        ).use {
            it.setString(1, REF)
            it.setObject(2, ACCOUNT)
            it.executeUpdate()
        }
        c.prepareStatement(
            """
            insert into mcp_connection_activity (connection_id, tool, capability, outcome, occurred_at)
            values (?, ?, ?, 'ALLOWED', to_timestamp(?))
            """.trimIndent(),
        ).use {
            it.setObject(1, CONNECTION)
            it.setString(2, TOOL)
            it.setString(3, CAPABILITY)
            it.setLong(4, LAST_USED_EPOCH_SECOND)
            it.executeUpdate()
        }
    }

    const val EDGE = "service-account-openbank-edge"
    const val STATES = ".*MCP connection.*"
    const val STATE_WITH_ACTIVITY = "an MCP connection with activity exists for the customer"
    const val STATE_NOT_OWNED = "the MCP connection belongs to another customer"

    // Fixed values — must match customer-edge's consumer pact.
    val PARTY: UUID = UUID.fromString("5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90")
    val OTHER_PARTY: UUID = UUID.fromString("0b6e6c1a-2f3d-4e5f-8a9b-1c2d3e4f5a6b")
    val CONNECTION: UUID = UUID.fromString("c0ffee00-aaaa-4bbb-8ccc-16650a000001")
    val ACCOUNT: UUID = UUID.fromString("c0ffee00-aaaa-4bbb-8ccc-16650a000002")
    const val CLIENT = "mcp-hosted-reference"
    const val CLIENT_NAME = "Reference Assistant"
    const val LAST_USED_EPOCH_SECOND = 1_800_000_000L
    const val TOOL = "get_balance"
    const val CAPABILITY = "ACCOUNT_READ_BALANCES"
    private const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
    private val REF = "16650".repeat(12) + "abcd"
}
