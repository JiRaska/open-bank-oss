// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.domain.model.AccountStanding
import com.openbank.account.domain.model.StandingReason
import com.openbank.account.domain.model.restriction.AccountRestrictionStanding
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.security.Roles
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.InjectMock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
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

    @ParameterizedTest
    @EnumSource(value = ReadRoute::class, names = ["ID", "IBAN"])
    @TestSecurity(user = "service-account-openbank-edge", roles = [Roles.OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "00000000-0000-0000-0000-0000000000ed"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `ownership refusal happens before restriction read`(route: ReadRoute) {
        val account = openAccountFixture()

        val response = given()
            .accept(ContentType.JSON)
            .header(CustomerContext.HEADER, UUID.randomUUID().toString())
            .get(route.path(account))
            .andReturn()

        assertThat(response.statusCode).isEqualTo(404)
        Mockito.verifyNoInteractions(standingService)
    }

    @ParameterizedTest
    @EnumSource(value = ReadRoute::class, names = ["ID", "IBAN"])
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `restricted standing is composed for every account read route`(route: ReadRoute) {
        val account = openAccountFixture()
        stubStanding(account.id, restricted())

        val response = readAccount(route, account)

        assertThat(response.statusCode).isEqualTo(200)
        assertThat(response.header("Cache-Control")).isEqualTo("no-store")
        assertThat(response.jsonPath().getBoolean("${route.standingPath(account)}.mayDebit")).isFalse()
        assertThat(response.jsonPath().getBoolean("${route.standingPath(account)}.mayCredit")).isTrue()
        assertThat(response.jsonPath().getString("${route.standingPath(account)}.reason"))
            .isEqualTo("ACCOUNT_FROZEN")
        assertThat(response.jsonPath().getString("${route.standingPath(account)}.restrictionReason"))
            .isEqualTo("ACCOUNT_RESTRICTED")
        verifyStandingRead(account.id)
    }

    @ParameterizedTest
    @EnumSource(value = ReadRoute::class, names = ["ID", "IBAN"])
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `fresh unrestricted standing preserves the original response`(route: ReadRoute) {
        val account = openAccountFixture()
        stubStanding(account.id, unrestricted())

        val response = readAccount(route, account)

        assertThat(response.statusCode).isEqualTo(200)
        assertThat(response.jsonPath().getBoolean("${route.standingPath(account)}.mayDebit")).isTrue()
        assertThat(response.jsonPath().getBoolean("${route.standingPath(account)}.mayCredit")).isTrue()
        assertThat(response.jsonPath().getString("${route.standingPath(account)}.reason")).isNull()
        assertThat(response.jsonPath().getString("${route.standingPath(account)}.restrictionReason")).isNull()
        verifyStandingRead(account.id)
    }

    @ParameterizedTest
    @EnumSource(value = ReadRoute::class, names = ["ID", "IBAN"])
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `stale standing fails closed for every account read route`(route: ReadRoute) {
        val account = openAccountFixture()
        stubStanding(account.id, unknown(Instant.now().minus(Duration.ofMinutes(10))))

        assertUnknown(readAccount(route, account), route, account)
        verifyStandingRead(account.id)
    }

    @ParameterizedTest
    @EnumSource(value = ReadRoute::class, names = ["ID", "IBAN"])
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `projection outage fails closed for every account read route`(route: ReadRoute) {
        val account = openAccountFixture()
        stubStanding(account.id, unknown(null))

        assertUnknown(readAccount(route, account), route, account)
        verifyStandingRead(account.id)
    }

    private fun assertUnknown(response: io.restassured.response.Response, route: ReadRoute, account: OpenedAccount) {
        val path = route.standingPath(account)
        assertThat(response.statusCode).isEqualTo(200)
        assertThat(response.jsonPath().getBoolean("$path.mayDebit")).isFalse()
        assertThat(response.jsonPath().getBoolean("$path.mayCredit")).isFalse()
        assertThat(response.jsonPath().getString("$path.reason")).isEqualTo("ACCOUNT_FROZEN")
        assertThat(response.jsonPath().getString("$path.restrictionReason")).isEqualTo("ACCOUNT_RESTRICTION_UNKNOWN")
    }

    private fun readAccount(route: ReadRoute, account: OpenedAccount) = given()
        .accept(ContentType.JSON)
        .get(route.path(account))
        .andReturn()
        .also { assertThat(it.header("Cache-Control")).isEqualTo("no-store") }

    private fun ReadRoute.path(account: OpenedAccount): String = when (this) {
        ReadRoute.ID -> "/api/v1/accounts/${account.id}"
        ReadRoute.IBAN -> "/api/v1/accounts/iban/${account.iban}"
        ReadRoute.PARTY -> "/api/v1/accounts?partyId=$partyId"
        ReadRoute.SEARCH -> "/api/v1/accounts/search?q=${account.iban.take(12)}"
        ReadRoute.ACTIVE -> "/api/v1/accounts/active"
    }

    private fun ReadRoute.standingPath(account: OpenedAccount): String = when (this) {
        ReadRoute.ID, ReadRoute.IBAN -> "standing"
        ReadRoute.PARTY, ReadRoute.SEARCH, ReadRoute.ACTIVE ->
            "data.find { it.id == '${account.id}' }.standing"
    }

    private fun restricted() = AccountRestrictionStanding(
        standing = AccountStanding(false, true, StandingReason.ACCOUNT_RESTRICTED),
        activeRestrictionIds = setOf(UUID.randomUUID()),
        watermark = Instant.now(),
        fresh = true,
    )

    private fun unrestricted() = AccountRestrictionStanding(
        standing = AccountStanding(true, true, null),
        activeRestrictionIds = emptySet(),
        watermark = Instant.now(),
        fresh = true,
    )

    private fun unknown(watermark: Instant?) = AccountRestrictionStanding(
        standing = null,
        activeRestrictionIds = emptySet(),
        watermark = watermark,
        fresh = false,
    )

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

    private fun openAccount(): String = openAccountFixture().id

    private fun openAccountFixture(): OpenedAccount = given()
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
        .let { OpenedAccount(it.getString("id"), it.getString("accountNumber")) }

    private data class OpenedAccount(val id: String, val iban: String)

    enum class ReadRoute {
        ID,
        IBAN,
        PARTY,
        SEARCH,
        ACTIVE,
    }

    private companion object {
        const val OPERATOR = "00000000-0000-0000-0000-000000000099"
        val PRODUCT_ID: UUID = UUID.fromString("00000000-2222-0000-0000-000000000001")
    }
}
