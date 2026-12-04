// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.infrastructure.persistence.repository.McpGrantPauseStore
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * The real SQL behind anomaly auto-pause and the customer's SCA resume: a mocked port cannot see
 * a wrong column, a missing revision bump or a compare-and-set that matches nothing.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class McpGrantPauseStoreIT {

    @Inject
    lateinit var store: McpGrantPauseStore

    private val party = UUID.randomUUID()
    private val connection = UUID.randomUUID()

    @Test
    fun `pause stops every active grant of the connection and nothing else`() {
        val read = seed(connection)
        val propose = seed(connection)
        val other = seed(UUID.randomUUID())

        val paused = onEventLoop { store.pause(read, connection, "mcp-anomaly-auto-pause:KEY_CHURN") }

        assertThat(paused).isEqualTo(2)
        listOf(read, propose).forEach {
            assertThat(state(it)).isEqualTo(Triple("SUSPENDED", "mcp-anomaly-auto-pause:KEY_CHURN", 1L))
        }
        assertThat(state(other).first).isEqualTo("ACTIVE")
    }

    @Test
    fun `resume is all or nothing on the exact revisions the approval was bound to`() {
        val a = seed(connection)
        val b = seed(connection)
        onEventLoop { store.pause(a, connection, "mcp-anomaly-auto-pause:PROPOSAL_BURST") }

        assertThat(onEventLoop { store.resumeAutoPaused(party, mapOf(a to 1L, b to 0L)) }).isFalse()
        assertThat(state(a).first).isEqualTo("SUSPENDED")
        assertThat(state(b).first).isEqualTo("SUSPENDED")

        assertThat(onEventLoop { store.resumeAutoPaused(UUID.randomUUID(), mapOf(a to 1L, b to 1L)) }).isFalse()

        assertThat(onEventLoop { store.resumeAutoPaused(party, mapOf(a to 1L, b to 1L)) }).isTrue()
        assertThat(state(a)).isEqualTo(Triple("ACTIVE", null, 2L))
        assertThat(state(b)).isEqualTo(Triple("ACTIVE", null, 2L))
    }

    @Test
    fun `an operator suspension is never lifted by the customer resume`() {
        val g = seed(connection)
        jdbc {
            it.createStatement().executeUpdate(
                "UPDATE delegation_grants SET status = 'SUSPENDED', closed_reason = 'mcp-anomaly-auto-pause:forged-by-operator-tool' WHERE id = '$g'",
            )
        }
        // Even a reason that LOOKS like an auto-pause is not resumable without AUTO_ANOMALY provenance.
        assertThat(onEventLoop { store.resumeAutoPaused(party, mapOf(g to 1L)) }).isFalse()
        assertThat(onEventLoop { store.hasBankHold(party, connection) }).isTrue()
        assertThat(state(g).first).isEqualTo("SUSPENDED")
    }

    @Test
    fun `a BANK provenance written by the operator surface is never customer-resumable`() {
        val g = seed(connection)
        onEventLoop { store.pause(g, connection, "mcp-anomaly-auto-pause:KEY_CHURN") }
        // The write #17995's operator surface performs (provenance-only takeover).
        jdbc {
            it.createStatement().executeUpdate("UPDATE delegation_grants SET pause_provenance = 'BANK' WHERE id = '$g'")
        }

        assertThat(state(g)).isEqualTo(Triple("SUSPENDED", "mcp-anomaly-auto-pause:KEY_CHURN", 2L))
        assertThat(onEventLoop { store.hasBankHold(party, connection) }).isTrue()
        assertThat(onEventLoop { store.resumeAutoPaused(party, mapOf(g to 1L)) }).isFalse()
        assertThat(onEventLoop { store.resumeAutoPaused(party, mapOf(g to 2L)) }).isFalse()
        val back = runCatching {
            jdbc {
                it.createStatement().executeUpdate(
                    "UPDATE delegation_grants SET pause_provenance = 'AUTO_ANOMALY' WHERE id = '$g'",
                )
            }
        }
        assertThat(back.isFailure).isTrue()
        assertThat(state(g).first).isEqualTo("SUSPENDED")
    }

    @Test
    fun `a connection revoked after the hold check still defeats the resume CAS`() {
        val g = seed(connection)
        onEventLoop { store.pause(g, connection, "mcp-anomaly-auto-pause:PROPOSAL_BURST") }
        assertThat(onEventLoop { store.hasBankHold(party, connection) }).isFalse()
        // The race window: revocation lands between the service's hold check and the CAS.
        jdbc {
            it.createStatement().executeUpdate(
                "UPDATE mcp_connect_requests SET revoked_at = now() WHERE connection_id = '$connection'",
            )
        }

        assertThat(onEventLoop { store.resumeAutoPaused(party, mapOf(g to 1L)) }).isFalse()
        assertThat(state(g).first).isEqualTo("SUSPENDED")
    }

    private fun seed(conn: UUID): UUID {
        val id = UUID.randomUUID()
        seedConnection(conn)
        jdbc { c ->
            c.prepareStatement(
                """
                INSERT INTO delegation_grants
                    (id, grantor_party_id, grantee_party_id, grantee_type, grantee_client_id, grantee_key_thumbprint,
                     resource_type, resource_id, valid_from, valid_to, status, mcp_connection_id)
                VALUES (?, ?, ?, 'MCP_CLIENT', 'client-a', 'NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs',
                        'ACCOUNT', gen_random_uuid(), now() - interval '1 day', now() + interval '1 day', 'ACTIVE', ?)
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, id)
                s.setObject(2, party)
                s.setObject(3, DelegationGrant.mcpClientGranteeId("client-a"))
                s.setObject(4, conn)
                s.executeUpdate()
            }
        }
        return id
    }

    /** The FK target: one activated connect request per connection (shape of McpBalanceGrantProviderFixture). */
    private fun seedConnection(conn: UUID) = jdbc { c ->
        c.prepareStatement(
            """
            INSERT INTO mcp_connect_requests
                (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                 challenge_id, context_sha256, code_binding_ref, staged_at, refresh_family_ref,
                 connection_id, activated_at, grant_valid_until)
            VALUES (?, ?, 'client-a', 'NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs', 'localhost',
                    'https://mcp.test/customer/mcp', ARRAY['openid'], now() + interval '1 hour', gen_random_uuid(),
                    ?, ?, now() - interval '1 minute', ?, ?, now() - interval '30 seconds', now() + interval '1 day')
            ON CONFLICT DO NOTHING
            """.trimIndent(),
        ).use { s ->
            val ref = conn.toString().replace("-", "")
            s.setString(1, (ref + ref).take(64))
            s.setObject(2, party)
            s.setString(3, "2".repeat(64))
            s.setString(4, (ref + "3".repeat(64)).take(64))
            s.setString(5, (ref + "4".repeat(64)).take(64))
            s.setObject(6, conn)
            s.executeUpdate()
        }
    }

    private fun state(id: UUID): Triple<String, String?, Long> = jdbc { c ->
        c.createStatement().executeQuery(
            "SELECT status, closed_reason, lifecycle_revision FROM delegation_grants WHERE id = '$id'",
        ).use { rs ->
            rs.next()
            Triple(rs.getString(1), rs.getString(2), rs.getLong(3))
        }
    }

    private fun <T> jdbc(block: (Connection) -> T): T {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use(block)
    }

    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) { block() }
    }
}
