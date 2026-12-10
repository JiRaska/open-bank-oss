// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.TippingOffClass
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito
import java.time.Instant
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
class AccountRestrictionStandingPageRestIT {

    @InjectMock
    lateinit var projection: AccountRestrictionProjection

    @InjectMock
    lateinit var coverage: AccountRestrictionCoverage

    private val partyId = UUID.randomUUID()

    @BeforeEach
    fun resetRestrictionPorts() {
        Mockito.reset(projection, coverage)
    }

    @ParameterizedTest
    @EnumSource(ReadRoute::class)
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `restricted standing is composed for every paged account read route`(route: ReadRoute) {
        val account = openAccount()
        val accountId = account.id
        val now = Instant.now()
        stubCoverage(now)
        runBlocking {
            Mockito.doReturn(listOf(activeRestriction(accountId, now)))
                .`when`(projection).findForAccount(accountId, partyId)
        }

        val standing = readStanding(route, account)

        assertThat(standing["mayDebit"]).isEqualTo(false)
        assertThat(standing["mayCredit"]).isEqualTo(true)
        assertThat(standing["reason"]).isEqualTo("ACCOUNT_FROZEN")
        assertThat(standing["restrictionReason"]).isEqualTo("ACCOUNT_RESTRICTED")
        verifyRestrictionRead(accountId)
    }

    @ParameterizedTest
    @EnumSource(ReadRoute::class)
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `fresh unrestricted standing preserves every paged account read route`(route: ReadRoute) {
        val account = openAccount()
        val accountId = account.id
        stubCoverage(Instant.now())
        runBlocking {
            Mockito.doReturn(emptyList<AccountRestriction>())
                .`when`(projection).findForAccount(accountId, partyId)
        }

        val standing = readStanding(route, account)

        assertThat(standing["mayDebit"]).isEqualTo(true)
        assertThat(standing["mayCredit"]).isEqualTo(true)
        assertThat(standing["reason"]).isNull()
        assertThat(standing["restrictionReason"]).isNull()
        verifyRestrictionRead(accountId)
    }

    @ParameterizedTest
    @EnumSource(ReadRoute::class)
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `stale standing fails closed for every paged account read route`(route: ReadRoute) {
        val account = openAccount()
        val accountId = account.id
        stubCoverage(Instant.now().minusSeconds(600))
        runBlocking {
            Mockito.doReturn(emptyList<AccountRestriction>())
                .`when`(projection).findForAccount(accountId, partyId)
        }

        assertUnknown(readStanding(route, account))
        verifyRestrictionRead(accountId)
    }

    @ParameterizedTest
    @EnumSource(ReadRoute::class)
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `projection outage fails closed for every paged account read route`(route: ReadRoute) {
        val account = openAccount()
        val accountId = account.id
        stubCoverage(Instant.now())
        runBlocking {
            Mockito.doThrow(ProjectionUnavailable("projection unavailable"))
                .`when`(projection).findForAccount(accountId, partyId)
        }

        assertUnknown(readStanding(route, account))
        verifyRestrictionRead(accountId)
    }

    private fun stubCoverage(watermark: Instant): Unit = runBlocking {
        Mockito.doReturn(watermark).`when`(coverage).verifiedAt()
    }

    private fun verifyRestrictionRead(accountId: UUID): Unit = runBlocking {
        Mockito.verify(coverage).verifiedAt()
        Mockito.verify(projection).findForAccount(accountId, partyId)
    }

    private fun readStanding(route: ReadRoute, account: OpenedAccount) = given()
        .accept(ContentType.JSON)
        .get(route.path(account))
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getMap<String, Any?>("data.find { it.id == '${account.id}' }.standing")

    private fun assertUnknown(standing: Map<String, Any?>) {
        assertThat(standing["mayDebit"]).isEqualTo(false)
        assertThat(standing["mayCredit"]).isEqualTo(false)
        assertThat(standing["reason"]).isEqualTo("ACCOUNT_FROZEN")
        assertThat(standing["restrictionReason"]).isEqualTo("ACCOUNT_RESTRICTION_UNKNOWN")
    }

    private fun activeRestriction(accountId: UUID, now: Instant) = AccountRestriction(
        restriction = Restriction(
            identity = RestrictionIdentity(
                restrictionId = UUID.randomUUID(),
                source = RestrictionSource.OPERATOR,
                scope = RestrictionScope.Account(accountId),
            ),
            revision = 1,
            disposition = RestrictionDisposition.HOLD,
            amount = RestrictionAmount.Full,
            protectedAmount = null,
            tippingOff = TippingOffClass.NONE,
            contentSha256 = "0".repeat(64),
        ),
        watermark = now,
        projectedAt = now,
    )

    private fun openAccount(): OpenedAccount = given()
        .contentType(ContentType.JSON)
        .header("Idempotency-Key", UUID.randomUUID().toString())
        .body(
            mapOf(
                "partyId" to partyId,
                "productId" to PRODUCT_ID,
                "accountType" to "CURRENT",
                "currencyCode" to "CZK",
                "legalName" to "Restriction Standing Page Test",
            ),
        )
        .post("/api/v1/accounts")
        .then()
        .statusCode(201)
        .extract()
        .jsonPath()
        .let { OpenedAccount(UUID.fromString(it.getString("id")), it.getString("accountNumber")) }

    private data class OpenedAccount(val id: UUID, val iban: String)

    enum class ReadRoute {
        PARTY,
        SEARCH,
        ACTIVE,
    }

    private fun ReadRoute.path(account: OpenedAccount): String = when (this) {
        ReadRoute.PARTY -> "/api/v1/accounts?partyId=$partyId"
        ReadRoute.SEARCH -> "/api/v1/accounts/search?q=${account.iban.take(12)}"
        ReadRoute.ACTIVE -> "/api/v1/accounts/active"
    }

    private class ProjectionUnavailable(message: String) : RuntimeException(message)

    private companion object {
        const val OPERATOR = "00000000-0000-0000-0000-000000000099"
        val PRODUCT_ID: UUID = UUID.fromString("00000000-2222-0000-0000-000000000001")
    }
}
