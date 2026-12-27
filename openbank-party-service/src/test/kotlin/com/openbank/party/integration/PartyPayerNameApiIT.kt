// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.aMapWithSize
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.sql.DriverManager
import java.util.UUID

/** Only psd2-service reads a payer name, only of an active individual, and it reads nothing but the name (#15016). */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_it")],
)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PartyPayerNameApiIT {

    companion object {
        const val EDGE = "service-account-openbank-edge"
        const val PSD2 = "service-account-openbank-psd2"
        const val MCP = "service-account-openbank-mcp-service"
        const val SUBJECT = "00000000-0000-4000-8000-000000015016"
        private lateinit var partyId: UUID
    }

    private fun payerName() = given().`when`().get("/api/v1/parties/$partyId/payer-name").then()

    private fun setStatus(status: String) = set("status", status)

    private fun set(column: String, value: String) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { connection ->
            connection.prepareStatement("UPDATE parties SET $column = ? WHERE party_id = ?").use {
                it.setString(1, value)
                it.setObject(2, partyId)
                check(it.executeUpdate() == 1) { "party row not found" }
            }
        }
    }

    @Test
    @Order(1)
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `a party exists`() {
        partyId = UUID.fromString(
            given().contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString()).body(
                """{"partyType":"INDIVIDUAL","legalName":"Payer Name Probe","dateOfBirth":"1990-01-01",
                    "nationality":"CZ","email":"payer-${UUID.randomUUID()}@example.cz"}""",
            ).`when`().post("/api/v1/parties").then().statusCode(201).extract().path<String>("id"),
        )
    }

    @Test
    @Order(2)
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `psd2-service reads the name of an active party and nothing else`() {
        setStatus("ACTIVE")
        payerName().statusCode(200)
            .body("\$", aMapWithSize<String, Any>(1))
            .body("legalName", equalTo("Payer Name Probe"))
    }

    @Test
    @Order(3)
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `a suspended party has no payer name`() {
        setStatus("SUSPENDED")
        payerName().statusCode(404)
        setStatus("ACTIVE")
    }

    @Test
    @Order(3)
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `a business has no payer name, because one signature may not be enough`() {
        listOf("COMPANY", "SOLE_TRADER", "TRUST").forEach {
            set("party_type", it)
            payerName().statusCode(404)
        }
        set("party_type", "INDIVIDUAL")
        payerName().statusCode(200)
    }

    @Test
    @Order(4)
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-mcp-service"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `another service account is refused`() {
        payerName().statusCode(403)
    }

    @Test
    @Order(5)
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-mcp-service"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `the name of the caller alone is not enough`() {
        payerName().statusCode(403)
    }
}
