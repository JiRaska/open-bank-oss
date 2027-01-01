// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.it

import io.restassured.RestAssured.given
import org.eclipse.microprofile.config.ConfigProvider
import java.math.BigDecimal
import java.sql.DriverManager
import java.util.UUID

/**
 * A funded pocket as a test precondition. Initialise only opens an empty pocket, so the opening
 * figure is written straight to the row: no movement, no event, nothing else for a test to see.
 */
fun seedPocket(account: UUID, amount: String, currency: String = "CZK") {
    given().contentType("application/json").body("""{"currency":"$currency"}""")
        .post("/api/v1/balances/$account/initialize").then().statusCode(201)
    val config = ConfigProvider.getConfig()
    DriverManager.getConnection(
        config.getValue("quarkus.datasource.jdbc.url", String::class.java),
        config.getValue("quarkus.datasource.username", String::class.java),
        config.getValue("quarkus.datasource.password", String::class.java),
    ).use { connection ->
        connection.prepareStatement(
            "UPDATE balances SET booked_amount = ?, available_amount = ? WHERE account_id = ? AND currency = ?",
        ).use { statement ->
            statement.setBigDecimal(1, BigDecimal(amount))
            statement.setBigDecimal(2, BigDecimal(amount))
            statement.setObject(3, account)
            statement.setString(4, currency)
            check(statement.executeUpdate() == 1) { "no pocket to seed for $account $currency" }
        }
    }
}
