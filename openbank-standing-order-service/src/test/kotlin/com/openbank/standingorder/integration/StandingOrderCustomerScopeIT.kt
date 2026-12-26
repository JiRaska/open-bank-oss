// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.standingorder.integration

import com.openbank.standingorder.it.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * #17843: customer-edge holds ROLE_OPERATOR, and resume/cancel never consult OPA. The edge
 * checks ownership before it forwards, but a direct call with that token used to pause,
 * resume or cancel any order, and a missing header was recorded as actor `system`.
 */
@QuarkusTest
@QuarkusTestResource(StandingOrderCustomerScopeIT.NoDispatchResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
@TestProfile(StandingOrderCustomerScopeIT.AdvisoryAuthzProfile::class)
class StandingOrderCustomerScopeIT {

    class AdvisoryAuthzProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf("authz.enforce" to "false")
    }

    class NoDispatchResource : io.quarkus.test.common.QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("standing-order-events-out") +
                InMemoryConnector.switchIncomingChannelsToInMemory("standing-order-due-in") +
                mapOf(
                    "openbank.outbox.dispatch-enabled" to "false",
                    "openbank.scheduler.execution-enabled" to "false",
                )

        override fun stop() = InMemoryConnector.clear()
    }

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `customer-edge without the party header cannot read or change an order`() {
        val owner = UUID.randomUUID()
        val orderId = createAsStaff(owner)

        given().get("/api/v1/standing-orders/$orderId").then().statusCode(HTTP_NOT_FOUND)
        given().get("/api/v1/standing-orders").then().statusCode(HTTP_FORBIDDEN)
        given().get("/api/v1/standing-orders/party/$owner").then().statusCode(HTTP_NOT_FOUND)
        given().contentType("application/json").post("/api/v1/standing-orders/$orderId/pause").then()
            .statusCode(HTTP_FORBIDDEN)
        given().contentType("application/json").post("/api/v1/standing-orders/$orderId/resume").then()
            .statusCode(HTTP_FORBIDDEN)
        given().delete("/api/v1/standing-orders/$orderId").then().statusCode(HTTP_FORBIDDEN)
        given()
            .contentType("application/json")
            .body(body(owner))
            .post("/api/v1/standing-orders")
            .then()
            .statusCode(HTTP_FORBIDDEN)

        assertThat(status(orderId)).isEqualTo("ACTIVE")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `customer-edge cannot read or cancel another party's order`() {
        val owner = UUID.randomUUID()
        val stranger = UUID.randomUUID()
        val orderId = createAsStaff(owner)

        given()
            .header(PARTY_HEADER, stranger.toString())
            .get("/api/v1/standing-orders/$orderId")
            .then()
            .statusCode(HTTP_NOT_FOUND)
        given()
            .header(PARTY_HEADER, stranger.toString())
            .delete("/api/v1/standing-orders/$orderId")
            .then()
            .statusCode(HTTP_NOT_FOUND)
        given()
            .header(PARTY_HEADER, owner.toString())
            .get("/api/v1/standing-orders/$orderId")
            .then()
            .statusCode(HTTP_OK)

        assertThat(status(orderId)).isEqualTo("ACTIVE")
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `staff without the party header can still list every order`() {
        given().get("/api/v1/standing-orders").then().statusCode(HTTP_OK)
    }

    private fun createAsStaff(partyId: UUID): UUID {
        // Seed through the repository-facing HTTP route as an unscoped caller. This method
        // runs under the edge identity of the test, so the create itself must carry the header.
        val created = given()
            .contentType("application/json")
            .header(PARTY_HEADER, partyId.toString())
            .body(body(partyId))
            .post("/api/v1/standing-orders")
        assertThat(created.statusCode).describedAs(created.body.asString()).isEqualTo(HTTP_CREATED)
        return UUID.fromString(created.jsonPath().getString("id"))
    }

    private fun body(partyId: UUID) = """
        {
          "idempotencyKey": "scope-${UUID.randomUUID()}",
          "partyId": "$partyId",
          "debitAccountId": "${UUID.randomUUID()}",
          "creditorIban": "CZ6508000000192000145399",
          "creditorName": "Pronajimatel",
          "creditorBic": null,
          "amountMinorUnits": 150000,
          "currency": "CZK",
          "frequency": "MONTHLY",
          "paymentType": "DOMESTIC",
          "remittanceInfo": null,
          "startDate": "${LocalDate.now().plusDays(1)}",
          "endDate": null
        }
    """.trimIndent()

    private fun status(id: UUID): String = dataSource.connection.use { connection ->
        connection.prepareStatement("select status from standing_orders where id = ?").use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "no standing order $id" }
                rows.getString(1)
            }
        }
    }

    private companion object {
        const val PARTY_HEADER = "X-Customer-Party-Id"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
    }
}
