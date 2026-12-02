// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.integration

import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * #16650 retention driven by the REAL scheduler (a direct call would supply the Vert.x context the
 * scheduler does not — the #2148 trap): a 91-day-old row disappears, an 89-day-old one stays.
 */
@QuarkusTest
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(McpConnectionActivityRetentionIT.FastRetentionProfile::class)
class McpConnectionActivityRetentionIT {

    class FastRetentionProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.delegation.mcp-activity-retention.every" to "2s",
        )
    }

    private fun connect() = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    @Test
    fun `the scheduler purges activity past 90 days and keeps the rest`() {
        val connection = UUID.fromString("0198f2aa-0000-7000-8000-000016650001")
        connect().use { c ->
            c.prepareStatement(
                """
                insert into mcp_connect_requests
                    (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                     challenge_id, context_sha256, code_binding_ref, staged_at, refresh_family_ref,
                     connection_id, activated_at, grant_valid_until)
                values (?, gen_random_uuid(), 'mcp-hosted-reference', 'NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs',
                        '127.0.0.1', 'https://mcp.test/customer/mcp', array['openid'], now() + interval '1 minute',
                        gen_random_uuid(), ?, ?, now() - interval '1 minute', ?, ?, now() - interval '30 seconds',
                        now() + interval '1 day')
                on conflict (request_ref) do nothing
                """.trimIndent(),
            ).use { s ->
                s.setString(1, "1".repeat(60) + "6650")
                s.setString(2, "2".repeat(60) + "6650")
                s.setString(3, "3".repeat(60) + "6650")
                s.setString(4, "4".repeat(60) + "6650")
                s.setObject(5, connection)
                s.executeUpdate()
            }
            for ((tool, age) in listOf("get_balance" to "91 days", "list_accounts" to "89 days")) {
                c.prepareStatement(
                    """
                    insert into mcp_connection_activity (connection_id, tool, capability, outcome, occurred_at)
                    values (?, ?, 'ACCOUNT_READ_BALANCES', 'ALLOWED', now() - interval '$age')
                    """.trimIndent(),
                ).use { s ->
                    s.setObject(1, connection)
                    s.setString(2, tool)
                    s.executeUpdate()
                }
            }
        }
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline && tools(connection).size > 1) Thread.sleep(250)
        assertThat(tools(connection)).containsExactly("list_accounts")
    }

    private fun tools(connection: UUID): List<String> = connect().use { c ->
        c.prepareStatement("select tool from mcp_connection_activity where connection_id = ?").use { s ->
            s.setObject(1, connection)
            s.executeQuery().use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() }
        }
    }
}
