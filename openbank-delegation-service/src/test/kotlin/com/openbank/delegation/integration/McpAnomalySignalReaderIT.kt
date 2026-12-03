// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.application.usecase.McpAnomalySignalReader
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.PaymentProposalStatus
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
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The anomaly signals read from real rows (review on #18031): the new-payee history is exact at any
 * age, so a party with more than 50 proposals in a day to a payee it already knew does NOT read as
 * paying new payees — the false positive a "newest 50 rows" window produced.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class McpAnomalySignalReaderIT {

    @Inject
    lateinit var reader: McpAnomalySignalReader

    private val party = UUID.randomUUID()
    private val connection = UUID.randomUUID()

    @Test
    fun `a busy day to a known payee counts no new payees, real new ones do, own-account never`() {
        val grant = seed(connection)
        val known = "CZ6508000000192000145399"
        proposal(grant, known, minutesAgo = 72 * 60)
        repeat(60) { proposal(grant, known, minutesAgo = 120) }
        proposal(grant, "DE89370400440532013000", minutesAgo = 90)
        proposal(grant, "FR1420041010050500013M02606", minutesAgo = 30)
        ownAccountTransfer(grant, minutesAgo = 10)

        val (_, signals) = requireNotNull(onEventLoop { reader.read(domainProposal(grant)) })

        // DE and FR are new; the 60 rows to a payee first used 72 h ago are not; the own-account
        // transfer has no payee and never counts.
        assertThat(signals.newPayeeProposalsLast24h).isEqualTo(2)
        // Last hour on this grant: FR (30 min) and the transfer (10 min); DE at 90 min is outside.
        assertThat(signals.proposalsByGrantLastHour).isEqualTo(2)
    }

    @Test
    fun `history older than the window is what makes a payee known, at any age`() {
        val grant = seed(connection)
        proposal(grant, "DE89370400440532013000", minutesAgo = 400L * 24 * 60)
        proposal(grant, "DE89370400440532013000", minutesAgo = 180)
        val (_, signals) = requireNotNull(onEventLoop { reader.read(domainProposal(grant)) })
        assertThat(signals.newPayeeProposalsLast24h).isZero()
    }

    @Test
    fun `the recent set is capped at MAX_RECENT rows`() {
        val grant = seed(connection)
        repeat(McpAnomalySignalReader.MAX_RECENT + 50) { i -> proposal(grant, "XX%030d".format(i), minutesAgo = 200) }
        val (_, signals) = requireNotNull(onEventLoop { reader.read(domainProposal(grant)) })
        assertThat(signals.newPayeeProposalsLast24h).isEqualTo(McpAnomalySignalReader.MAX_RECENT)
    }

    private fun domainProposal(grant: UUID): PaymentProposal {
        val id = UUID.randomUUID()
        val payload = PaymentProposalPayload(
            PaymentProposalOperationType.SEPA_PAYMENT,
            UUID.randomUUID(),
            "DE89370400440532013000",
            "Payee",
            BigDecimal("1.00"),
            "EUR",
        )
        val now = OffsetDateTime.now()
        return PaymentProposal(
            id, party, grant, "client-a", payload, PaymentProposal.canonicalSha256(id, party, payload),
            PaymentProposalStatus.PENDING, now, now.plusHours(1),
        )
    }

    private fun ownAccountTransfer(grant: UUID, minutesAgo: Long) = jdbc { c ->
        c.prepareStatement(
            """
            INSERT INTO delegation_payment_proposals
                (id, party_id, grant_id, mcp_client_id, operation_type, debtor_account_id, destination_account_id,
                 amount, currency, payload_sha256, status, revision, created_at, expires_at)
            VALUES (gen_random_uuid(), ?, ?, 'client-a', 'OWN_ACCOUNT_TRANSFER', gen_random_uuid(), gen_random_uuid(),
                    1.00, 'EUR', ?, 'PENDING', 0, now() - make_interval(mins => ?),
                    now() - make_interval(mins => ?) + interval '1 day')
            """.trimIndent(),
        ).use { s ->
            s.setObject(1, party)
            s.setObject(2, grant)
            s.setString(3, "b".repeat(64))
            s.setInt(4, minutesAgo.toInt())
            s.setInt(5, minutesAgo.toInt())
            s.executeUpdate()
        }
    }

    private fun proposal(grant: UUID, iban: String, minutesAgo: Long) = jdbc { c ->
        c.prepareStatement(
            """
            INSERT INTO delegation_payment_proposals
                (id, party_id, grant_id, mcp_client_id, operation_type, debtor_account_id, creditor_iban,
                 creditor_name, amount, currency, payload_sha256, status, revision, created_at, expires_at)
            VALUES (gen_random_uuid(), ?, ?, 'client-a', 'SEPA_PAYMENT', gen_random_uuid(), ?, 'Payee', 1.00, 'EUR',
                    ?, 'PENDING', 0, now() - make_interval(mins => ?), now() - make_interval(mins => ?) + interval '1 day')
            """.trimIndent(),
        ).use { s ->
            s.setObject(1, party)
            s.setObject(2, grant)
            s.setString(3, iban)
            s.setString(4, "a".repeat(64))
            s.setInt(5, minutesAgo.toInt())
            s.setInt(6, minutesAgo.toInt())
            s.executeUpdate()
        }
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
            // A grant loads only with at least one capability (domain invariant).
            c.prepareStatement(
                "INSERT INTO delegation_capabilities (grant_id, capability) VALUES (?, 'ACCOUNT_PROPOSE_PAYMENT')",
            ).use { s ->
                s.setObject(1, id)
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
