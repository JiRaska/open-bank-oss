// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.it.TestAccountStanding
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/**
 * Direct credit reads published account standing before the first application (#19363).
 * ACTIVE and DORMANT publish mayCredit true; closed, frozen and not-yet-activated publish false.
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.balance.it.PostgresRedpandaTestResource::class)
@TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_API"])
class BalanceCreditStandingIT {

    @AfterEach
    fun clearStanding() {
        TestAccountStanding.answers.clear()
    }

    @Test
    fun `a credit is refused when standing says the account may not be credited`() {
        val accountId = openPocket()
        TestAccountStanding.answers[accountId] = TestAccountStanding.Answer.REFUSED

        Given {
            contentType("application/json")
            body("""{"amount":"10.00","currency":"CZK","referenceId":"closed-credit"}""")
        } When {
            post("/api/v1/balances/$accountId/credit")
        } Then {
            statusCode(422)
            body("code", equalTo("ACCOUNT_NOT_CREDITABLE"))
        }

        assertBooked(accountId, "100.00")
    }

    @Test
    fun `a credit fails closed when standing cannot be read`() {
        val accountId = openPocket()
        TestAccountStanding.answers[accountId] = TestAccountStanding.Answer.UNAVAILABLE

        Given {
            contentType("application/json")
            body("""{"amount":"10.00","currency":"CZK","referenceId":"unknown-standing"}""")
        } When {
            post("/api/v1/balances/$accountId/credit")
        } Then {
            statusCode(503)
            body("code", equalTo("ACCOUNT_STANDING_UNAVAILABLE"))
        }

        assertBooked(accountId, "100.00")
    }

    @Test
    fun `a replayed credit still succeeds after standing refuses a new credit`() {
        val accountId = openPocket()
        val body = """{"amount":"10.00","currency":"CZK","referenceId":"replay-credit"}"""

        Given {
            contentType("application/json")
            this.body(body)
        } When {
            post("/api/v1/balances/$accountId/credit")
        } Then {
            statusCode(200)
        }

        TestAccountStanding.answers[accountId] = TestAccountStanding.Answer.REFUSED
        Given {
            contentType("application/json")
            this.body(body)
        } When {
            post("/api/v1/balances/$accountId/credit")
        } Then {
            statusCode(200)
        }

        assertBooked(accountId, "110.00")
    }

    private fun openPocket(): UUID {
        val accountId = UUID.randomUUID()
        Given {
            contentType("application/json")
            body("""{"currency":"CZK","initialAmount":"100.00"}""")
        } When {
            post("/api/v1/balances/$accountId/initialize")
        } Then {
            statusCode(201)
        }
        return accountId
    }

    private fun assertBooked(accountId: UUID, expected: String) {
        val booked = (
            Given { this } When {
                get("/api/v1/balances/$accountId/CZK")
            } Then {
                statusCode(200)
            }
            ).extract().jsonPath().getString("bookedAmount")
        check(BigDecimal(booked).compareTo(BigDecimal(expected)) == 0) {
            "bookedAmount was $booked, expected $expected"
        }
    }
}
