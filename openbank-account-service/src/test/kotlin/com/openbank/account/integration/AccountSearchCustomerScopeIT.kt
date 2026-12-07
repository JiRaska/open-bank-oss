// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.account.integration

import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.security.Roles
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * A customer-scoped IBAN search is restricted in the SQL, so the page, `hasNextPage` and the cursor
 * are built only from the caller's own rows: paging with limit=1 through a fragment that also matches
 * other parties' accounts (seeded before and after the caller's) never yields a foreign row, a foreign
 * cursor, or an empty page that still says `hasNextPage` (an existence oracle).
 */
@QuarkusTest
@QuarkusTestResource(
    value = com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
class AccountSearchCustomerScopeIT {

    private val productId = UUID.fromString("00000000-2222-0000-0000-000000000001")

    private fun open(party: UUID): Pair<String, String> {
        val body = given()
            .contentType("application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body(
                """{"partyId":"$party","productId":"$productId","accountType":"CURRENT",""" +
                    """"currencyCode":"CZK","legalName":"Scope Test"}""",
            )
            .post("/api/v1/accounts").then().statusCode(201).extract().jsonPath()
        return body.getString("id") to body.getString("accountNumber")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = [Roles.OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "00000000-0000-0000-0000-0000000000ed"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `customer-scoped search pages only the caller's rows and its cursor never names a foreign account`() {
        val own = UUID.randomUUID()
        val foreign = UUID.randomUUID()
        open(foreign)
        val ownIds = mutableSetOf(open(own).first)
        open(foreign)
        val (secondOwn, number) = open(own)
        ownIds += secondOwn
        open(foreign)
        // The bank-code segment is shared by every account here, so this fragment matches all parties.
        val fragment = number.substring(4, 8)

        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val req = given()
                .header(CustomerContext.HEADER, own.toString())
                .queryParam("q", fragment)
                .queryParam("limit", 1)
            cursor?.let { req.queryParam("cursor", it) }
            val page = req.get("/api/v1/accounts/search").then().statusCode(200).extract().jsonPath()
            val ids = page.getList("data.id", String::class.java)
            assertThat(page.getList("data.partyId", String::class.java)).containsOnly(own.toString())
            assertThat(ids).hasSize(1)
            seen += ids
            cursor = page.getString("pagination.nextCursor")
            if (page.getBoolean("pagination.hasNextPage")) {
                assertThat(CursorEncoder.decode(cursor!!)).isIn(ownIds)
            }
        } while (page.getBoolean("pagination.hasNextPage") && seen.size < 10)
        assertThat(seen).containsExactlyInAnyOrderElementsOf(ownIds)
    }
}
