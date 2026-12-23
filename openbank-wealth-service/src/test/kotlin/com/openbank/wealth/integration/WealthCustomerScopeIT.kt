// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.wealth.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * #17843: customer-edge holds a service token and stamps `X-Customer-Party-Id`. By-id routes used
 * to act on the holding id alone, so that token could read, revalue or withdraw any holding when
 * the edge check was skipped or the header dropped.
 */
@QuarkusTest
@QuarkusTestResource(WealthCustomerScopeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class WealthCustomerScopeIT {

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("wealth-events-out")

        override fun stop() = InMemoryConnector.clear()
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
    fun `customer-edge without the party header cannot touch a holding`() {
        val owner = UUID.randomUUID()
        val id = declareAs(owner)

        given().get("/api/v1/holdings/$id").then().statusCode(HTTP_NOT_FOUND)
        given().get("/api/v1/holdings/$id/valuations").then().statusCode(HTTP_NOT_FOUND)
        given().get("/api/v1/holdings").then().statusCode(HTTP_BAD_REQUEST)
        given().contentType("application/json").body(DECLARE_BODY).post("/api/v1/holdings")
            .then().statusCode(HTTP_BAD_REQUEST)
        given().contentType("application/json").body(REVALUE_BODY).put("/api/v1/holdings/$id/valuation")
            .then().statusCode(HTTP_NOT_FOUND)
        given().delete("/api/v1/holdings/$id").then().statusCode(HTTP_NOT_FOUND)

        assertThat(status(id)).isEqualTo("ACTIVE")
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
    fun `customer-edge cannot read or withdraw another party's holding`() {
        val owner = UUID.randomUUID()
        val stranger = UUID.randomUUID()
        val id = declareAs(owner)

        given().header(PARTY_HEADER, stranger.toString()).get("/api/v1/holdings/$id")
            .then().statusCode(HTTP_NOT_FOUND)
        given().header(PARTY_HEADER, stranger.toString()).get("/api/v1/holdings/$id/valuations")
            .then().statusCode(HTTP_NOT_FOUND)
        given().header(PARTY_HEADER, stranger.toString()).contentType("application/json")
            .body(REVALUE_BODY).put("/api/v1/holdings/$id/valuation")
            .then().statusCode(HTTP_NOT_FOUND)
        given().header(PARTY_HEADER, stranger.toString()).delete("/api/v1/holdings/$id")
            .then().statusCode(HTTP_NOT_FOUND)
        given().header(PARTY_HEADER, owner.toString()).get("/api/v1/holdings/$id")
            .then().statusCode(HTTP_OK)

        assertThat(status(id)).isEqualTo("ACTIVE")
        assertThat(valuationCount(id)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `staff without the party header can still read a holding by id`() {
        val id = declareAs(UUID.randomUUID())

        given().get("/api/v1/holdings/$id").then().statusCode(HTTP_OK)
    }

    private fun declareAs(party: UUID): String = given()
        .contentType("application/json")
        .header(PARTY_HEADER, party.toString())
        .body(DECLARE_BODY)
        .post("/api/v1/holdings")
        .then().statusCode(HTTP_CREATED)
        .extract().path("holdingId")

    private fun status(id: String): String = query(id, "select status from declared_holdings where holding_id = ?")

    private fun valuationCount(id: String): Int =
        query(id, "select count(*) from declared_holding_valuations where holding_id = ?").toInt()

    private fun query(id: String, sql: String): String {
        val url = ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java)
        return DriverManager.getConnection(url, "openbank", "openbank_secret").use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "no row for $id" }
                    rows.getString(1)
                }
            }
        }
    }

    private companion object {
        const val PARTY_HEADER = "X-Customer-Party-Id"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_NOT_FOUND = 404
        const val DECLARE_BODY = """
            {
              "holdingType": "COLLECTIBLE",
              "label": "scope holding",
              "valuation": {
                "amount": 250000.00,
                "currency": "CZK",
                "valuedAt": "2026-09-01",
                "source": "CUSTOMER_DECLARED"
              },
              "ownershipShare": 1,
              "documentIds": []
            }
        """
        const val REVALUE_BODY =
            """{"valuation":{"amount":400000.00,"currency":"CZK","valuedAt":"2026-09-10","source":"EXPERT_APPRAISAL"}}"""
    }
}
