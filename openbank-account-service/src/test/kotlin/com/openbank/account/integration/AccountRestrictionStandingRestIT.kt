// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.domain.model.AccountStanding
import com.openbank.account.domain.model.StandingReason
import com.openbank.account.domain.model.restriction.AccountRestrictionStanding
import com.openbank.libs.security.Roles
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.InjectMock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.time.Duration
import java.time.Instant
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
class AccountRestrictionStandingRestIT {

    @InjectMock
    lateinit var standingService: AccountRestrictionStandingService

    private val partyId = UUID.randomUUID()

    @BeforeEach
    fun resetStandingService() {
        Mockito.reset(standingService)
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `GET account returns restricted standing from the projection`() {
        val accountId = openAccount()
        stubStanding(
            accountId,
            AccountRestrictionStanding(
                standing = AccountStanding(false, true, StandingReason.ACCOUNT_RESTRICTED),
                activeRestrictionIds = setOf(UUID.randomUUID()),
                watermark = Instant.now(),
                fresh = true,
            ),
        )

        val response = getAccount(accountId)

        assertThat(response.statusCode).isEqualTo(200)
        assertThat(response.jsonPath().getBoolean("standing.mayDebit")).isFalse()
        assertThat(response.jsonPath().getBoolean("standing.mayCredit")).isTrue()
        assertThat(response.jsonPath().getString("standing.reason")).isEqualTo("ACCOUNT_FROZEN")
        assertThat(response.jsonPath().getString("standing.restrictionReason")).isEqualTo("ACCOUNT_RESTRICTED")
        verifyStandingRead(accountId)
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `GET account preserves original standing when fresh projection is unrestricted`() {
        val accountId = openAccount()
        stubStanding(
            accountId,
            AccountRestrictionStanding(
                standing = AccountStanding(true, true, null),
                activeRestrictionIds = emptySet(),
                watermark = Instant.now(),
                fresh = true,
            ),
        )

        val response = getAccount(accountId)

        assertThat(response.statusCode).isEqualTo(200)
        assertThat(response.jsonPath().getString("status")).isEqualTo("ACTIVE")
        assertThat(response.jsonPath().getBoolean("standing.mayDebit")).isTrue()
        assertThat(response.jsonPath().getBoolean("standing.mayCredit")).isTrue()
        assertThat(response.jsonPath().getString("standing.reason")).isNull()
        verifyStandingRead(accountId)
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `GET account returns explicit unknown standing during projection outage`() {
        val accountId = openAccount()
        stubStanding(
            accountId,
            AccountRestrictionStanding(
                standing = null,
                activeRestrictionIds = emptySet(),
                watermark = null,
                fresh = false,
            ),
        )

        val response = getAccount(accountId)

        assertThat(response.statusCode).isEqualTo(200)
        assertThat(response.jsonPath().getBoolean("standing.mayDebit")).isFalse()
        assertThat(response.jsonPath().getBoolean("standing.mayCredit")).isFalse()
        assertThat(response.jsonPath().getString("standing.reason")).isEqualTo("ACCOUNT_FROZEN")
        assertThat(response.jsonPath().getString("standing.restrictionReason")).isEqualTo("ACCOUNT_RESTRICTION_UNKNOWN")
        verifyStandingRead(accountId)
    }

    private fun stubStanding(accountId: String, standing: AccountRestrictionStanding): Unit = runBlocking {
        Mockito.doReturn(standing).`when`(standingService).standing(
            UUID.fromString(accountId),
            partyId,
            Duration.ofMinutes(5),
        )
    }

    private fun verifyStandingRead(accountId: String): Unit = runBlocking {
        Mockito.verify(standingService).standing(
            UUID.fromString(accountId),
            partyId,
            Duration.ofMinutes(5),
        )
    }

    private fun getAccount(accountId: String) = given()
        .accept(ContentType.JSON)
        .get("/api/v1/accounts/$accountId")
        .andReturn()

    private fun openAccount(): String = given()
        .contentType(ContentType.JSON)
        .header("Idempotency-Key", UUID.randomUUID().toString())
        .body(
            mapOf(
                "partyId" to partyId,
                "productId" to PRODUCT_ID,
                "accountType" to "CURRENT",
                "currencyCode" to "CZK",
                "legalName" to "Restriction Standing Test",
            ),
        )
        .post("/api/v1/accounts")
        .then()
        .statusCode(201)
        .extract()
        .jsonPath()
        .getString("id")

    private companion object {
        const val OPERATOR = "00000000-0000-0000-0000-000000000099"
        val PRODUCT_ID: UUID = UUID.fromString("00000000-2222-0000-0000-000000000001")
    }
}
