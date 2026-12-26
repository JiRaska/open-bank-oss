// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.integration

import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * Reservation writes decide the caller from the verified token (#17843). A customer-acting
 * token that omits `X-Customer-Party-Id` must not reserve, confirm, or release another party's
 * grant: a null caller skips the grantee check.
 */
@QuarkusTest
@QuarkusTestResource(SpendReservationOutboxWriteIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class SpendReservationCustomerScopeIT {

    private val grantor: UUID = UUID.randomUUID()
    private val grantee: UUID = UUID.randomUUID()

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `customer-edge without the party header cannot reserve confirm or release`() {
        val grantId = seedGrant()
        reserve(grantId, null, "edge-missing").then().statusCode(HTTP_FORBIDDEN)
        assertThat(reservationCount(grantId)).isZero()

        val reservationId = reserve(grantId, grantee, "edge-present")
            .then().statusCode(HTTP_CREATED)
            .extract().path<String>("reservationId")

        settle(grantId, reservationId, "confirm", null).then().statusCode(HTTP_FORBIDDEN)
        settle(grantId, reservationId, "release", null).then().statusCode(HTTP_FORBIDDEN)
        assertThat(reservationState(reservationId)).isEqualTo("RESERVED")
    }

    @Test
    @TestSecurity(user = "svc", roles = ["ROLE_API"])
    fun `staff without the party header can still reserve`() {
        val grantId = seedGrant()
        reserve(grantId, null, "staff-unscoped").then().statusCode(HTTP_CREATED)
        assertThat(reservationCount(grantId)).isEqualTo(1)
    }

    private fun seedGrant(): UUID {
        val id = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into delegation_grants
                    (id, grantor_party_id, grantee_party_id, resource_type, resource_id, approval_policy,
                     daily_limit_amount, daily_limit_currency, valid_from, valid_to, status, created_at, updated_at)
                values (?, ?, ?, 'ACCOUNT', ?, 'SOLO', 5000.00, 'CZK',
                        now() - interval '1 day', now() + interval '30 days', 'ACTIVE', now(), now())
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, id)
                ps.setObject(2, grantor)
                ps.setObject(3, grantee)
                ps.setObject(4, UUID.randomUUID())
                ps.executeUpdate()
            }
            c.prepareStatement(
                "insert into delegation_capabilities (grant_id, capability) values (?, 'ACCOUNT_INITIATE_PAYMENT')",
            ).use { ps ->
                ps.setObject(1, id)
                ps.executeUpdate()
            }
        }
        return id
    }

    private fun reserve(grantId: UUID, customer: UUID?, key: String) = RestAssured.given()
        .contentType(ContentType.JSON)
        .apply { if (customer != null) header(CUSTOMER_PARTY_HEADER, customer.toString()) }
        .body("""{"amount": 100.00, "currency": "CZK", "idempotencyKey": "$key"}""")
        .post("/api/v1/delegations/$grantId/reservations")

    private fun settle(grantId: UUID, reservationId: String, verb: String, customer: UUID?) = RestAssured.given()
        .contentType(ContentType.JSON)
        .apply { if (customer != null) header(CUSTOMER_PARTY_HEADER, customer.toString()) }
        .post("/api/v1/delegations/$grantId/reservations/$reservationId/$verb")

    private fun reservationCount(grantId: UUID): Int = jdbc().use { c ->
        c.prepareStatement("select count(*) from delegation_spend_reservations where grant_id = ?").use { ps ->
            ps.setObject(1, grantId)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }
    }

    private fun reservationState(reservationId: String): String = jdbc().use { c ->
        c.prepareStatement("select state from delegation_spend_reservations where id = ?::uuid").use { ps ->
            ps.setString(1, reservationId)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getString(1)
            }
        }
    }

    private fun jdbc(): Connection {
        val url = ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java)
        return DriverManager.getConnection(url, "openbank", "openbank_secret")
    }

    private companion object {
        const val EDGE = "service-account-openbank-edge"
        const val CUSTOMER_PARTY_HEADER = "X-Customer-Party-Id"
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
    }
}
