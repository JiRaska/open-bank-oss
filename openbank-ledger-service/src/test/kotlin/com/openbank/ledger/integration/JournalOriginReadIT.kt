// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * ADR-0392 (#17855): the journal READ exposes the submitter the ledger stamped from the
 * authenticated caller; a body-supplied submitter, under either spelling, is ignored.
 * Falsified: with the stamped principal replaced by the forged body value in
 * LedgerResource.bookJournal, this test goes red.
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.ledger.it.PostgresRedpandaTestResource::class)
class JournalOriginReadIT {

    @Test
    @TestSecurity(user = CALLER, roles = ["ROLE_OPERATOR"])
    fun `journal read returns the authenticated submitter, never a body-supplied one`() {
        val controls = controlAccounts()
        val transaction = UUID.randomUUID()
        val line = { gl: String, side: String, pocket: UUID? ->
            mapOf(
                "glAccountId" to controls.getValue(gl),
                "side" to side,
                "amount" to "3.00",
                "currencyCode" to "CZK",
                "baseAmount" to "3.00",
                "baseCurrencyCode" to "CZK",
                "subAccountId" to pocket,
            )
        }
        val posted = given().contentType("application/json").body(
            mapOf(
                "idempotencyKey" to "origin-read-$transaction",
                "transactionId" to transaction,
                "entryDate" to "2026-10-02",
                "valueDate" to "2026-10-02",
                "createdBy" to CALLER,
                "origin" to mapOf(
                    "kind" to "BILLING_FEE",
                    "sourceRecordId" to transaction,
                    "submitter" to FORGED,
                    "authenticatedSubmitter" to FORGED,
                ),
                "lines" to listOf(line("2100", "DEBIT", UUID.randomUUID()), line("1100", "CREDIT", null)),
            ),
        ).post("/api/v1/journals").then().statusCode(201).extract().jsonPath()

        val read = given().get("/api/v1/journals/${posted.getString("id")}").then().statusCode(200)
            .extract().jsonPath()

        assertThat(read.getString("origin.kind")).isEqualTo("BILLING_FEE")
        assertThat(read.getString("origin.submitter")).isEqualTo(CALLER)
    }

    @Test
    @TestSecurity(user = CALLER, roles = ["ROLE_OPERATOR"])
    fun `a journal posted without origin has no origin key on read`() {
        val controls = controlAccounts()
        val transaction = UUID.randomUUID()
        val posted = given().contentType("application/json").body(
            mapOf(
                "idempotencyKey" to "origin-none-$transaction",
                "transactionId" to transaction,
                "entryDate" to "2026-10-02",
                "valueDate" to "2026-10-02",
                "createdBy" to CALLER,
                "lines" to listOf(
                    mapOf(
                        "glAccountId" to controls.getValue("2100"),
                        "side" to "DEBIT",
                        "amount" to "1.00",
                        "currencyCode" to "CZK",
                        "baseAmount" to "1.00",
                        "baseCurrencyCode" to "CZK",
                    ),
                    mapOf(
                        "glAccountId" to controls.getValue("1100"),
                        "side" to "CREDIT",
                        "amount" to "1.00",
                        "currencyCode" to "CZK",
                        "baseAmount" to "1.00",
                        "baseCurrencyCode" to "CZK",
                    ),
                ),
            ),
        ).post("/api/v1/journals").then().statusCode(201).extract().jsonPath()

        val body = given().get("/api/v1/journals/${posted.getString("id")}").then().statusCode(200)
            .extract().asString()

        assertThat(body).doesNotContain("\"origin\"")
    }

    private fun controlAccounts(): Map<String, UUID> {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c ->
            c.createStatement().use { statement ->
                statement.executeQuery("select id,code from gl_accounts where code in ('2100','1100')").use { rs ->
                    buildMap { while (rs.next()) put(rs.getString(2), rs.getObject(1, UUID::class.java)) }
                }
            }
        }
    }

    private companion object {
        const val CALLER = "00000000-0000-0000-0000-000000000099"
        const val FORGED = "service-account-openbank-billing"
    }
}
