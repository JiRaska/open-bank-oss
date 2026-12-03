// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.path.json.JsonPath
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/**
 * ADR-0400 D7 through the real write boundary: customer-edge's agent-origin reference is stored
 * with the payment, published on its created event in the same transaction, part of the replay
 * binding, and immutable; nobody but the edge may assert one.
 */
@QuarkusTest
@QuarkusTestResource(DomesticPaymentOutboxAtomicityIT.NoDispatchInMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_domestic_payment_it")],
)
class DomesticInitiationOriginIT {
    @Inject
    lateinit var dataSource: DataSource

    private val debtorAccountId = UUID.randomUUID()
    private val proposalId = UUID.randomUUID()
    private val mandateId = UUID.randomUUID()

    private fun origin(revision: Long = 3) = mapOf(
        "channel" to "MCP_PROPOSAL",
        "proposalId" to proposalId.toString(),
        "mcpClientId" to "mcp-hosted-reference",
        "mandateId" to mandateId.toString(),
        "mandateRevision" to revision,
    )

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR", "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the edge's origin is stored, published with the payment, bound to replay and immutable`() {
        val key = "mcp-proposal-${UUID.randomUUID()}"
        val created = post(key, origin())
        assertThat(created.statusCode).describedAs(created.body.asString()).isEqualTo(HTTP_CREATED)
        val id = created.jsonPath().getString("id")

        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                SELECT p.origin_channel, p.origin_proposal_id, p.origin_mcp_client_id, p.origin_mandate_id,
                       p.origin_mandate_revision, o.payload
                FROM domestic_payments p JOIN domestic_payment_outbox o ON o.aggregate_id = p.payment_id
                WHERE p.payment_id = ?::uuid
                """.trimIndent(),
            ).use { s ->
                s.setString(1, id)
                s.executeQuery().use { r ->
                    check(r.next())
                    assertThat(r.getString(1)).isEqualTo("MCP_PROPOSAL")
                    assertThat(r.getObject(2, UUID::class.java)).isEqualTo(proposalId)
                    assertThat(r.getString(3)).isEqualTo("mcp-hosted-reference")
                    assertThat(r.getObject(4, UUID::class.java)).isEqualTo(mandateId)
                    assertThat(r.getLong(5)).isEqualTo(3)
                    val event = JsonPath(r.getString(6))
                    assertThat(event.getString("initiationOrigin.channel")).isEqualTo("MCP_PROPOSAL")
                    assertThat(event.getString("initiationOrigin.proposalId")).isEqualTo(proposalId.toString())
                    assertThat(event.getString("initiationOrigin.mandateId")).isEqualTo(mandateId.toString())
                }
            }
            // V24: the origin cannot be rewritten after the fact.
            val rewrite = runCatching {
                c.prepareStatement(
                    "UPDATE domestic_payments SET origin_mandate_revision = 4 WHERE payment_id = ?::uuid",
                )
                    .use { s ->
                        s.setString(1, id)
                        s.executeUpdate()
                    }
            }
            assertThat(rewrite.exceptionOrNull()).hasMessageContaining("immutable")
        }

        // Same key, different claimed origin: a different request, never a replay of this one.
        assertThat(post(key, origin(revision = 4)).statusCode).isEqualTo(HTTP_CONFLICT)
        val replay = post(key, origin())
        assertThat(replay.statusCode).isEqualTo(HTTP_CREATED)
        assertThat(replay.header("X-Idempotency-Replayed")).isEqualTo("true")
    }

    /**
     * A caller that CAN create domestic payments (the control below proves it) must still not assert
     * an origin. Without the control this test passed against a build with the check removed (CI
     * sabotage d-edge): another refusal answered 403 first, so it proved nothing about the origin.
     */
    @Test
    @TestSecurity(user = PAYMENTS_ACTOR, roles = ["ROLE_PAYMENTS"])
    fun `only the customer edge may assert an origin`() {
        val control = post("plain-${UUID.randomUUID()}", origin = null)
        assertThat(control.statusCode).describedAs(control.body.asString()).isEqualTo(HTTP_CREATED)

        val key = "mcp-proposal-${UUID.randomUUID()}"
        assertThat(post(key, origin()).statusCode).isEqualTo(HTTP_FORBIDDEN)
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*) FROM domestic_payments WHERE idempotency_key = ?").use { s ->
                s.setString(1, key)
                s.executeQuery().use { r ->
                    check(r.next())
                    assertThat(r.getInt(1)).isZero()
                }
            }
        }
    }

    private fun post(key: String, origin: Map<String, Any>?): Response = RestAssured.given()
        .contentType(ContentType.JSON)
        .header("Idempotency-Key", key)
        .body(
            mapOf(
                "debtorAccountId" to debtorAccountId,
                "debtorAccountNumber" to "1234567899",
                "debtorBankCode" to "0800",
                "debtorName" to "Alice Example",
                "creditorAccountNumber" to "9876543211",
                "creditorBankCode" to "0100",
                "creditorName" to "Brno Utility",
                "amount" to "100.00".toBigDecimal(),
                "currency" to "CZK",
                "priority" to "STANDARD",
            ) + (origin?.let { mapOf("initiationOrigin" to it) } ?: emptyMap()),
        ).post("/api/v1/domestic-payments")

    private companion object {
        const val EDGE = "service-account-openbank-edge"
        const val PAYMENTS_ACTOR = "00000000-0000-0000-0000-000000000099"
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
    }
}
