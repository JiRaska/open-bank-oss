// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.path.json.JsonPath
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * ADR-0400 D7 on the SEPA rail through the real write boundary: customer-edge's agent-origin
 * reference is stored, published on the created event in the same transaction, part of the
 * request fingerprint (same key, different origin = 409), immutable, and refused from anyone else.
 */
@QuarkusTest
@QuarkusTestResource(SepaPaymentOutboxAtomicityIT.NoDispatchInMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.sepa.it.PostgresRedisTestResource::class)
class SepaInitiationOriginIT {

    @Inject
    lateinit var dataSource: DataSource

    private val proposalId = UUID.randomUUID()
    private val mandateId = UUID.randomUUID()
    private val debtor = UUID.randomUUID()

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the edge's origin is stored, published, bound to the key and immutable`() {
        val key = "mcp-proposal-${UUID.randomUUID()}"
        val created = post(key, body(revision = 2))
        assertThat(created.statusCode).describedAs(created.asString()).isEqualTo(HTTP_CREATED)
        val id = created.jsonPath().getString("id")

        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                SELECT p.origin_channel, p.origin_proposal_id, p.origin_mandate_revision, o.payload
                FROM sepa_payments p JOIN sepa_payment_outbox o ON o.aggregate_id = p.payment_id
                WHERE p.payment_id = ?::uuid
                """.trimIndent(),
            ).use { s ->
                s.setString(1, id)
                s.executeQuery().use { r ->
                    check(r.next())
                    assertThat(r.getString(1)).isEqualTo("MCP_PROPOSAL")
                    assertThat(r.getObject(2, UUID::class.java)).isEqualTo(proposalId)
                    assertThat(r.getLong(3)).isEqualTo(2)
                    val event = JsonPath(r.getString(4))
                    assertThat(event.getString("initiationOrigin.proposalId")).isEqualTo(proposalId.toString())
                    assertThat(event.getString("initiationOrigin.mcpClientId")).isEqualTo("mcp-hosted-reference")
                }
            }
            val rewrite = runCatching {
                c.prepareStatement("UPDATE sepa_payments SET origin_mandate_revision = 9 WHERE payment_id = ?::uuid")
                    .use { s ->
                        s.setString(1, id)
                        s.executeUpdate()
                    }
            }
            assertThat(rewrite.exceptionOrNull()).hasMessageContaining("immutable")
        }

        assertThat(post(key, body(revision = 3)).statusCode).isEqualTo(HTTP_CONFLICT)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-standing-order", roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "0e0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a91"),
            Claim(key = "azp", value = "openbank-standing-order"),
            Claim(key = "preferred_username", value = "service-account-openbank-standing-order"),
        ],
    )
    fun `only the customer edge may assert an origin`() {
        val key = "mcp-proposal-${UUID.randomUUID()}"
        assertThat(post(key, body(revision = 2)).statusCode).isEqualTo(HTTP_FORBIDDEN)
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*) FROM sepa_payments WHERE idempotency_key = ?").use { s ->
                s.setString(1, key)
                s.executeQuery().use { r ->
                    check(r.next())
                    assertThat(r.getInt(1)).isZero()
                }
            }
        }
    }

    @Test
    fun `the database refuses incomplete or invalid origin references`() {
        val invalidOrigins = listOf(
            Triple(null, "mcp-hosted-reference", 2L),
            Triple("MCP_PROPOSAL", "mcp client with spaces", 2L),
            Triple("MCP_PROPOSAL", "mcp-hosted-reference", -1L),
        )
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO sepa_payments (payment_id, idempotency_key, payment_type, status,
                    debtor_account_id, debtor_iban, debtor_name, creditor_iban, creditor_name, amount,
                    currency, end_to_end_id, origin_channel, origin_proposal_id, origin_mcp_client_id,
                    origin_mandate_id, origin_mandate_revision)
                VALUES (?, ?, 'SCT', 'RECEIVED', ?, 'CZ6508000000192000145399', 'Alice Example',
                    'DE89370400440532013000', 'Berlin Utility', 10.00, 'EUR', 'synthetic-e2e', ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                invalidOrigins.forEach { (channel, clientId, revision) ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setString(2, "mcp-origin-check-${UUID.randomUUID()}")
                    statement.setObject(3, debtor)
                    statement.setString(4, channel)
                    statement.setObject(5, proposalId)
                    statement.setString(6, clientId)
                    statement.setObject(7, mandateId)
                    statement.setLong(8, revision)
                    val failure = assertThrows<SQLException> { statement.executeUpdate() }
                    assertThat(failure.sqlState).isEqualTo("23514")
                    assertThat(failure.message).contains("chk_sepa_payment_origin")
                }
            }
        }
    }

    private fun post(key: String, json: String): Response = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", key)
        .body(json)
        .post("/api/v1/sepa-payments")

    private fun body(revision: Long) = """
        {
          "type": "SCT",
          "debtorAccountId": "$debtor",
          "debtorIban": "CZ6508000000192000145399",
          "debtorName": "Alice Example",
          "creditorIban": "DE89370400440532013000",
          "creditorName": "Berlin Utility",
          "creditorBic": "COBADEFFXXX",
          "amount": 10.00,
          "currency": "EUR",
          "remittanceInfo": "Utility bill",
          "endToEndId": null,
          "initiationOrigin": {
            "channel": "MCP_PROPOSAL",
            "proposalId": "$proposalId",
            "mcpClientId": "mcp-hosted-reference",
            "mandateId": "$mandateId",
            "mandateRevision": $revision
          }
        }
    """.trimIndent()

    private companion object {
        const val EDGE = "service-account-openbank-edge"
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
    }
}
