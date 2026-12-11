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
import org.junit.jupiter.api.Test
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
        stubProjection(accountId, listOf(activeRestriction(accountId, now)))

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
        stubProjection(accountId, emptyList())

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
        stubProjection(accountId, emptyList())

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
                .`when`(projection).findForAccounts(Mockito.anyList())
        }

        assertUnknown(readStanding(route, account))
        verifyRestrictionRead(accountId)
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = [Roles.OPERATOR])
    fun `mixed page preserves per-account standing and cursor pagination`() {
        val opened = listOf(openAccount(), openAccount(), openAccount(), openAccount())
        val orderedIds = given()
            .accept(ContentType.JSON)
            .queryParam("partyId", partyId)
            .queryParam("limit", 4)
            .get("/api/v1/accounts")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList<String>("data.id")
        val openedById = opened.associateBy { it.id.toString() }
        val restricted = openedById.getValue(orderedIds[0])
        val unrestricted = openedById.getValue(orderedIds[1])
        val unknown = openedById.getValue(orderedIds[2])
        val secondPageAccount = openedById.getValue(orderedIds[3])
        resetRestrictionPorts()
        val now = Instant.now()
        val firstBatch = listOf(restricted, unrestricted, unknown).map { it.id to partyId }
        val secondBatch = listOf(secondPageAccount.id to partyId)
        stubCoverage(now)
        runBlocking {
            Mockito.doReturn(
                mapOf(
                    restricted.id to listOf(activeRestriction(restricted.id, now)),
                    unrestricted.id to emptyList(),
                ),
            ).`when`(projection).findForAccounts(firstBatch)
            Mockito.doReturn(mapOf(secondPageAccount.id to emptyList<AccountRestriction>()))
                .`when`(projection).findForAccounts(secondBatch)
        }

        val firstPage = given()
            .accept(ContentType.JSON)
            .queryParam("partyId", partyId)
            .queryParam("limit", 3)
            .get("/api/v1/accounts")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
        val standings = firstPage.getMap<String, Map<String, Any?>>(
            "data.collectEntries { [(it.id): it.standing] }",
        )

        assertThat(standings.getValue(restricted.id.toString())["mayDebit"]).isEqualTo(false)
        assertThat(standings.getValue(restricted.id.toString())["restrictionReason"]).isEqualTo("ACCOUNT_RESTRICTED")
        assertThat(standings.getValue(unrestricted.id.toString())["mayDebit"]).isEqualTo(true)
        assertThat(standings.getValue(unrestricted.id.toString())["restrictionReason"]).isNull()
        assertUnknown(standings.getValue(unknown.id.toString()))
        assertThat(firstPage.getBoolean("pagination.hasNextPage")).isTrue()
        val cursor = firstPage.getString("pagination.nextCursor")
        assertThat(cursor).isNotBlank()

        val secondPage = given()
            .accept(ContentType.JSON)
            .queryParam("partyId", partyId)
            .queryParam("limit", 3)
            .queryParam("cursor", cursor)
            .get("/api/v1/accounts")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()

        assertThat(secondPage.getList<String>("data.id")).containsExactly(secondPageAccount.id.toString())
        assertThat(secondPage.getBoolean("pagination.hasNextPage")).isFalse()
        assertThat(secondPage.getString("pagination.nextCursor")).isNull()
        assertThat(secondPage.getBoolean("data[0].standing.mayDebit")).isTrue()
        runBlocking {
            Mockito.verify(coverage, Mockito.times(2)).verifiedAt()
            Mockito.verify(projection).findForAccounts(firstBatch)
            Mockito.verify(projection).findForAccounts(secondBatch)
            Mockito.verifyNoMoreInteractions(projection)
        }
    }

    private fun stubProjection(accountId: UUID, restrictions: List<AccountRestriction>): Unit = runBlocking {
        Mockito.doAnswer { invocation ->
            val accounts = invocation.getArgument<List<Pair<UUID, UUID>>>(0)
            accounts.associate { (requestedId, _) ->
                requestedId to if (requestedId == accountId) restrictions else emptyList()
            }
        }.`when`(projection).findForAccounts(Mockito.anyList())
    }

    private fun stubCoverage(watermark: Instant): Unit = runBlocking {
        Mockito.doReturn(watermark).`when`(coverage).verifiedAt()
    }

    private fun verifyRestrictionRead(accountId: UUID): Unit = runBlocking {
        Mockito.verify(coverage).verifiedAt()
        Mockito.verify(projection).findForAccounts(
            Mockito.argThat<List<Pair<UUID, UUID>>> { accounts ->
                accounts.any { it.first == accountId }
            } ?: emptyList(),
        )
        assertThat(
            Mockito.mockingDetails(projection).invocations.none { invocation ->
                invocation.method.name == "findForAccount"
            },
        ).isTrue()
    }

    private fun readStanding(route: ReadRoute, account: OpenedAccount) = given()
        .accept(ContentType.JSON)
        .get(route.path(account))
        .then()
        .statusCode(200)
        .header("Cache-Control", "no-store")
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
