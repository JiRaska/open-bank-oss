// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.UUID

/**
 * Initialise only opens an empty pocket. Funds arrive through booked movements and the arranged
 * overdraft limit through its own supervisory operation, so neither can be set here.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
class BalanceInitializeFundingIT {

    @ParameterizedTest
    @CsvSource("100.00, 0", "0, 100.00", "-1.00, 0", "0, -1.00")
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `an operator cannot open a pocket with a non-zero figure`(amount: String, limit: String) {
        assertRefused(amount, limit)
    }

    @Test
    @TestSecurity(user = "machine", roles = ["ROLE_API"])
    fun `a ROLE_API caller cannot open a funded pocket either`() {
        assertRefused("100.00", "0")
    }

    @Test
    @TestSecurity(user = "machine", roles = ["ROLE_API"])
    fun `the account-service shape with explicit zeros still opens the pocket`() {
        val account = UUID.randomUUID()
        initialize(account, "0.00", "0.00").statusCode(201).body("currency", equalTo("CZK"))
        given().get("/api/v1/balances/$account/CZK").then().statusCode(200)
            .body("bookedAmount", equalTo(0.0f))
            .body("arrangedOverdraftLimit", equalTo(0.0f))
    }

    private fun assertRefused(amount: String, limit: String) {
        val account = UUID.randomUUID()
        initialize(account, amount, limit).statusCode(400)
        given().get("/api/v1/balances/$account/CZK").then().statusCode(404)
    }

    private fun initialize(account: UUID, amount: String, limit: String) = given()
        .contentType("application/json")
        .body("""{"currency":"CZK","initialAmount":$amount,"arrangedOverdraftLimit":$limit}""")
        .post("/api/v1/balances/$account/initialize")
        .then()
}
