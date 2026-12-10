// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0400 D4/D6 with `openbank.delegation.mcp-mandate.required=true`: connect activation creates
 * the default spending mandate for every propose-capable grant, in the activation's own
 * transaction, and publishes one CONNECT_DEFAULT event per mandate. Read-only grants get none, and
 * a replayed activation creates nothing.
 */
@QuarkusTest
// Shares McpSpendingMandateRequiredIT's profile (mandates required, connect enabled): every extra
// QuarkusTestProfile is one more application boot in the module's test JVM.
@TestProfile(McpSpendingMandateRequiredIT.RequiredProfile::class)
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
class McpConnectDefaultMandateIT {

    @Inject
    lateinit var requests: McpConnectRequestStore

    @Inject
    lateinit var pool: Pool

    @Test
    fun `activation creates one default mandate per propose-capable grant and one event each`(): Unit = onEventLoop {
        val party = UUID.randomUUID()
        val proposeAccount = UUID.randomUUID()
        val readAccount = UUID.randomUUID()
        val stage = stageWith(
            party,
            McpConnectRequestStore.AccountSelection(
                proposeAccount,
                setOf("ACCOUNT_READ_BALANCES", "ACCOUNT_PROPOSE_PAYMENT"),
            ),
            McpConnectRequestStore.AccountSelection(readAccount, setOf("ACCOUNT_READ_BALANCES")),
        )
        val family = reference()
        val connection = checkNotNull(requests.activate(stage, family, null)).connectionId

        val mandates = rows(
            """
            SELECT g.resource_id, m.currency, m.max_per_payment, m.max_per_period, m.period_seconds,
                   m.payee_policy, m.expires_at = g.valid_to AS expiry_is_grant_end, m.id
            FROM mcp_spending_mandates m JOIN delegation_grants g ON g.id = m.grant_id
            WHERE g.mcp_connection_id = $1
            """,
            Tuple.of(connection),
        )
        assertThat(mandates).hasSize(1)
        val mandate = mandates.single()
        assertThat(mandate.getUUID("resource_id")).isEqualTo(proposeAccount)
        assertThat(mandate.getString("currency").trim()).isEqualTo("CZK")
        assertThat(mandate.getBigDecimal("max_per_payment")).isEqualByComparingTo(BigDecimal("5000.00"))
        assertThat(mandate.getBigDecimal("max_per_period")).isEqualByComparingTo(BigDecimal("20000.00"))
        assertThat(mandate.getLong("period_seconds")).isEqualTo(SEVEN_DAYS)
        assertThat(mandate.getString("payee_policy")).isEqualTo("KNOWN_PAYEES")
        assertThat(mandate.getBoolean("expiry_is_grant_end")).isTrue()

        val events = rows(
            """
            SELECT payload::jsonb ->> 'reason' AS reason, payload::jsonb ->> 'mandateId' AS mandate,
                   (payload::jsonb ->> 'scaConsumed')::boolean AS sca
            FROM delegation_outbox o JOIN delegation_grants g ON g.id = o.aggregate_id
            WHERE g.mcp_connection_id = $1 AND o.event_type = 'McpSpendingMandateChanged'
            """,
            Tuple.of(connection),
        )
        assertThat(events).hasSize(1)
        assertThat(events.single().getString("reason")).isEqualTo("CONNECT_DEFAULT")
        assertThat(events.single().getString("mandate")).isEqualTo(mandate.getUUID("id").toString())
        assertThat(events.single().getBoolean("sca")).isTrue()

        assertReplayCreatesNothing(stage, family, connection)
    }

    private suspend fun assertReplayCreatesNothing(
        stage: McpConnectRequestStore.StageBinding,
        family: String,
        connection: UUID,
    ) {
        val activationEvents = "SELECT count(*) FROM delegation_outbox o JOIN delegation_grants g " +
            "ON g.id = o.aggregate_id WHERE g.mcp_connection_id = $1 AND o.event_type = 'McpClientGrantActivated'"
        assertThat(count(activationEvents, connection)).isEqualTo(2)
        // The retry returns the original receipt and does not create any event.
        assertThat(requests.activate(stage, family, null)?.connectionId).isEqualTo(connection)
        assertThat(count(activationEvents, connection)).isEqualTo(2)
        assertThat(
            count(
                "SELECT count(*) FROM mcp_spending_mandates m JOIN delegation_grants g ON g.id = m.grant_id " +
                    "WHERE g.mcp_connection_id = $1",
                connection,
            ),
        ).isEqualTo(1)
        assertThat(
            count(
                "SELECT count(*) FROM delegation_outbox o JOIN delegation_grants g ON g.id = o.aggregate_id " +
                    "WHERE g.mcp_connection_id = $1 AND o.event_type = 'McpSpendingMandateChanged'",
                connection,
            ),
        ).isEqualTo(1)
    }

    private suspend fun stageWith(
        party: UUID,
        vararg accounts: McpConnectRequestStore.AccountSelection,
    ): McpConnectRequestStore.StageBinding {
        val request = McpConnectRequestStore.Request(
            requestRef = reference(),
            partyId = party,
            clientId = CLIENT,
            parJkt = JKT,
            redirectHost = "client.test",
            resource = "https://mcp.test/customer/mcp",
            scopes = setOf("openid"),
            // Whole seconds: the store reads the row back and compares it to the request exactly.
            expiresAt = OffsetDateTime.now().plusMinutes(2).withNano(0),
        )
        val owner = McpConnectRequestStore.Binding(party, CLIENT, JKT)
        val challenge = McpConnectRequestStore.Challenge(UUID.randomUUID(), reference())
        val stage = McpConnectRequestStore.StageBinding(request.requestRef, owner, challenge, reference())
        check(requests.register(request))
        check(requests.select(party, request.requestRef, accounts.toList()))
        check(requests.bindChallenge(request.requestRef, owner, challenge))
        check(requests.stage(stage))
        return stage
    }

    private suspend fun rows(sql: String, args: Tuple): List<Row> =
        pool.preparedQuery(sql.trimIndent()).execute(args).awaitSuspending().toList()

    private suspend fun count(sql: String, connection: UUID): Long =
        pool.preparedQuery(sql).execute(Tuple.of(connection)).awaitSuspending().first().getLong(0)

    private fun reference() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) { block() }
    }

    private companion object {
        const val CLIENT = "mcp-hosted-reference"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
        const val SEVEN_DAYS = 604_800L
    }
}
