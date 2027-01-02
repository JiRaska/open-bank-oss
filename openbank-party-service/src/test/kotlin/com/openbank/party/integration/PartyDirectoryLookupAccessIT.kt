// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.party.domain.model.PhoneDirectory
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID

/**
 * The phone directory answers customer-edge and nobody else. customer-edge is used here with the one
 * role its service account holds in realm-template.json, ROLE_OPERATOR, which staff hold as well.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_it")],
)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PartyDirectoryLookupAccessIT {

    companion object {
        const val SUBJECT = "00000000-0000-4000-8000-000000020270"
        const val PHONE = "+420601270102"
        private lateinit var partyId: String
    }

    private fun lookup() = given().contentType("application/json")
        .body("""{"phoneHashes":["${PhoneDirectory.hash(PHONE)}"]}""")
        .`when`().post("/api/v1/parties/directory/lookup").then()

    @Test
    @Order(1)
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `customer-edge finds a discoverable party by phone hash`() {
        partyId = given().contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString()).body(
            """{"partyType":"INDIVIDUAL","legalName":"Directory Probe","dateOfBirth":"1990-01-01",
                "nationality":"CZ","email":"directory-${UUID.randomUUID()}@example.cz","phone":"$PHONE"}""",
        ).`when`().post("/api/v1/parties").then().statusCode(201).extract().path("id")
        given().contentType("application/json").body("""{"discoverable":true}""")
            .`when`().put("/api/v1/parties/$partyId/discoverable").then().statusCode(200)

        lookup().statusCode(200).body("matches", hasSize<Any>(1)).body("matches[0].partyId", equalTo(partyId))
    }

    @Test
    @Order(2)
    @TestSecurity(user = "staff-operator", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "staff-operator"),
        ],
    )
    fun `an operator signed in to the console is refused`() {
        lookup().statusCode(403)
    }

    @Test
    @Order(3)
    @TestSecurity(user = "staff-admin", roles = ["ROLE_ADMIN", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "staff-admin"),
        ],
    )
    fun `an administrator signed in to the console is refused`() {
        lookup().statusCode(403)
    }

    @Test
    @Order(4)
    @TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_OPERATOR", "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
        ],
    )
    fun `another service account is refused, whichever role it holds`() {
        lookup().statusCode(403)
    }

    @Test
    @Order(5)
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR", "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `the name of the edge on a token of another client is not enough`() {
        lookup().statusCode(403)
    }
}
