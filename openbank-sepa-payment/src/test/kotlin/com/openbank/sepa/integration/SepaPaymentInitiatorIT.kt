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
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/** The creator of a payment (ADR-0374) through the real write boundary: from the token, stored once, not returned. */
@QuarkusTest
@QuarkusTestResource(SepaPaymentOutboxAtomicityIT.NoDispatchInMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.sepa.it.PostgresRedisTestResource::class)
class SepaPaymentInitiatorIT {

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a92"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = OPERATOR),
            Claim(key = "person_id", value = PERSON),
        ],
    )
    fun `the creator is stored from the token, cannot change and is not returned`() {
        val created = post()
        assertThat(created.statusCode).describedAs(created.asString()).isEqualTo(HTTP_CREATED)
        assertThat(created.asString()).doesNotContain(OPERATOR, PERSON)
        val id = created.jsonPath().getString("id")

        assertThat(creatorAndEvent(id).take(2)).containsExactly(OPERATOR, PERSON)
        assertThat(creatorAndEvent(id).last()).doesNotContain(OPERATOR, PERSON)
        for (change in listOf("initiated_by_account = 'other'", "initiator_person_id = NULL")) {
            val refused = assertThrows<SQLException> { update(change, id) }
            assertThat(refused.sqlState).isEqualTo(CHECK_VIOLATION)
            assertThat(refused.message).contains("immutable")
        }
        assertThat(update("updated_at = now()", id)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a92"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = OPERATOR),
        ],
    )
    fun `a token without a person stores the account only`() {
        val id = post().jsonPath().getString("id")

        assertThat(creatorAndEvent(id).take(2)).containsExactly(OPERATOR, null)
    }

    private fun creatorAndEvent(id: String): List<String?> = dataSource.connection.use { c ->
        c.prepareStatement(
            """
            SELECT p.initiated_by_account, p.initiator_person_id, o.payload
              FROM sepa_payments p JOIN sepa_payment_outbox o ON o.aggregate_id = p.payment_id
             WHERE p.payment_id = ?::uuid
            """.trimIndent(),
        ).use { s ->
            s.setString(1, id)
            s.executeQuery().use { r ->
                check(r.next())
                listOf(r.getString(1), r.getString(2), r.getString(3))
            }
        }
    }

    private fun update(change: String, id: String): Int = dataSource.connection.use { c ->
        c.prepareStatement("UPDATE sepa_payments SET $change WHERE payment_id = ?::uuid").use { s ->
            s.setString(1, id)
            s.executeUpdate()
        }
    }

    private fun post(): Response = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", "initiator-${UUID.randomUUID()}")
        .body(
            """
            {
              "type": "SCT",
              "debtorAccountId": "${UUID.randomUUID()}",
              "debtorIban": "CZ6508000000192000145399",
              "debtorName": "Alice Example",
              "creditorIban": "DE89370400440532013000",
              "creditorName": "Berlin Utility",
              "creditorBic": "COBADEFFXXX",
              "amount": 10.00,
              "currency": "EUR",
              "remittanceInfo": "Utility bill",
              "endToEndId": null
            }
            """.trimIndent(),
        )
        .post("/api/v1/sepa-payments")

    private companion object {
        const val OPERATOR = "sepa-operator-1"
        const val PERSON = "person-sepa-operator-1"
        const val HTTP_CREATED = 201
        const val CHECK_VIOLATION = "23514"
    }
}
