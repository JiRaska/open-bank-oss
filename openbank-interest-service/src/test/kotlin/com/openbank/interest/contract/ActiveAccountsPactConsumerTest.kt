// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.clients.account.api.AccountsApi
import com.openbank.clients.account.model.AccountBalanceResponse
import com.openbank.clients.account.model.AccountPage
import com.openbank.clients.account.model.AccountResponse
import com.openbank.clients.account.model.CursorPagination
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/**
 * Consumer-driven contract for the **accrual run's account discovery**: interest-service pages
 * `GET /api/v1/accounts/active` to find every account it accrues on (ADR-0143; issue #8345).
 *
 * Why it matters: the GENERATED [AccountPage] binds `data` as nullable, so a renamed `data` does
 * not fail loudly — the run simply finds zero accounts, or stops after the first page, and accrues
 * nothing. That is the quiet failure this contract turns into a red build (the adapter throws on a
 * page whose rows miss a field, but only if a row arrives at all). Each account row binds `id`,
 * `productId`, `accountType` and `currencyCode` non-null.
 *
 * It also covers the client's other two reads, `GET /api/v1/accounts/{id}/balance` (the per-account
 * booked-balance read) and `GET /api/v1/accounts/{id}` (the account detail the ADR-0339 B
 * tax-profile resolution chains account→partyId on). [AccountBalanceResponse] binds every field
 * nullable, so a renamed `currentBalance` arrives as null and the run accrues on nothing; the
 * provider state seeds the account and gives account-service's in-memory balance port a CZK
 * balance for it. All reads live in this one class because `pact.writer.overwrite=true` makes each
 * test class rewrite the whole interest-service -> account-service pact file.
 *
 * The client interface is the ADR-0319 sub-interface of the generated [AccountsApi]: the paths are
 * still reflected off the consumer's client (now the GENERATED annotations — that is the point of
 * the migration: the request side is the generated one), while the expected path stays a LITERAL
 * (CLAUDE.md "Contract tests", #2290).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class ActiveAccountsPactConsumerTest {

    // Strict on unknown keys, except the drifted pagination key: the provider sends
    // `hasNextPage` while the generated CursorPagination declares `hasMore` (account-service
    // spec drift, #18989) — mirrored with the same alias the client facade binds with.
    private val mapper = jacksonObjectMapper()
        .addMixIn(CursorPagination::class.java, WirePaginationMixin::class.java)

    private class WirePaginationMixin {
        @get:JsonAlias("hasNextPage")
        val hasMore: Boolean? = null
    }

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun activeAccountsPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET the first page of ACTIVE accounts for the accrual run")
        .path(EXPECTED_ACTIVE_PATH)
        .method("GET")
        .query("limit=$PAGE_LIMIT")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.minArrayLike("data", 1) { a ->
                    a.uuid("id")
                    a.uuid("productId")
                    a.stringType("accountType", "CURRENT")
                    a.stringType("currencyCode", "CZK")
                }
                o.`object`("pagination") { p ->
                    p.booleanType("hasNextPage", false)
                }
            }.build(),
        )
        .toPact()

    /**
     * The refusal half (ADR-0279 #3): with no M2M identity the call must answer 401 before the
     * handler runs. Replayed by `AccountNegativeAuthProviderVerificationTest`, which boots the provider without a test identity; the
     * positive twin filters this state out because its class-level `@TestSecurity` would
     * authenticate the replay and answer 200.
     */
    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun activeAccountsUnauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("GET the ACTIVE accounts page with no M2M identity is refused")
        .path(EXPECTED_ACTIVE_PATH)
        .method("GET")
        .query("limit=$PAGE_LIMIT")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "activeAccountsUnauthenticatedPact")
    fun `a discovery page with no identity is refused with 401, never listed`(mockServer: MockServer) {
        given()
            .baseUri(mockServer.getUrl())
            .queryParam("limit", PAGE_LIMIT)
            .get(clientDerivedActivePath())
            .then()
            .statusCode(401)
    }

    @Test
    @PactTestFor(pactMethod = "activeAccountsPact")
    fun `a page of active accounts binds with rows and a pagination flag the run can follow`(mockServer: MockServer) {
        assertClientPathMatchesContract()

        val raw = given()
            .baseUri(mockServer.getUrl())
            .queryParam("limit", PAGE_LIMIT)
            .get(clientDerivedActivePath())
            .then()
            .statusCode(200)
            .extract().asString()

        val page = mapper.readValue<AccountPage>(raw)
        // Non-empty is the assertion that matters: the generated DTO binds a renamed `data` as
        // null, which the adapter reads as an empty page — the silent zero-accrual run this
        // contract exists for.
        assertThat(page.data).isNotEmpty()
        assertThat(page.data!!.first().accountType).isNotBlank()
    }

    // --- booked-balance read (#8345). Same consumer->provider pair, so it lives in this class:
    // pact.writer.overwrite=true makes each test class rewrite the whole pact file, and a second
    // class for openbank-interest-service -> openbank-account-service would erase this one's
    // interactions (or this one would erase it), whichever ran last.

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountBalancePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a CZK balance exists for the pact account")
        .uponReceiving("GET the booked balance of an account the accrual run is about to accrue on")
        .path(EXPECTED_BALANCE_PATH)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("accountId", UUID.fromString(PACT_ACCOUNT_ID))
                o.decimalType("currentBalance", 0.0)
                o.stringValue("currencyCode", "CZK")
            }.build(),
        )
        .toPact()

    /**
     * The refusal half (ADR-0279 #3): with no M2M identity the call must answer 401 before the
     * handler runs. Replayed by `AccountNegativeAuthProviderVerificationTest`, which boots the provider without a test identity; the
     * positive twin filters this state out because its class-level `@TestSecurity` would
     * authenticate the replay and answer 200.
     */
    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountBalanceUnauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("GET a booked balance with no M2M identity is refused")
        .path(EXPECTED_BALANCE_PATH)
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "accountBalanceUnauthenticatedPact")
    fun `a balance read with no identity is refused with 401, never disclosed`(mockServer: MockServer) {
        given()
            .baseUri(mockServer.getUrl())
            .get(clientDerivedBalancePath())
            .then()
            .statusCode(401)
    }

    @Test
    @PactTestFor(pactMethod = "accountBalancePact")
    fun `the balance binds into AccountBalanceClientResponse with the three fields the run reads`(
        mockServer: MockServer,
    ) {
        assertThat(clientDerivedBalancePath())
            .describedAs("AccountServiceClient's @Path no longer produces the path this pact pins")
            .isEqualTo(EXPECTED_BALANCE_PATH)

        val raw = given().baseUri(mockServer.getUrl())
            .get(clientDerivedBalancePath()).then().statusCode(200).extract().asString()

        val balance = mapper.readValue(raw, AccountBalanceResponse::class.java)
        assertThat(balance.accountId).isEqualTo(UUID.fromString(PACT_ACCOUNT_ID))
        assertThat(balance.currentBalance).isNotNull()
        assertThat(balance.currencyCode).isEqualTo("CZK")
    }

    // --- account-detail read (ADR-0339 B). Same consumer->provider pair, so it lives in this class:
    // pact.writer.overwrite=true makes each test class rewrite the whole pact file, and a second
    // class for openbank-interest-service -> openbank-account-service would erase this one's
    // interactions (or this one would erase it), whichever ran last.
    //
    // The tax-profile resolution (PartyTaxProfileProvider) chains account → partyId → party type →
    // AML profile; this pins the first hop. partyId binds non-null — a renamed field would arrive
    // as null and every resolution would fail safe to the conservative default, silently.

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountDetailPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an ACTIVE CZK account exists for tax-profile resolution")
        .uponReceiving("GET the account's detail to resolve its party for tax profiling")
        .path(EXPECTED_DETAIL_PATH)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("id", UUID.fromString(PACT_DETAIL_ACCOUNT_ID))
                o.stringValue("accountType", "SAVINGS")
                o.uuid("partyId", UUID.fromString(PACT_PARTY_ID))
                o.stringValue("currencyCode", "CZK")
                o.stringValue("status", "ACTIVE")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "accountDetailPact")
    fun `the account detail binds into AccountDetailClientResponse with the partyId the tax resolution chains on`(
        mockServer: MockServer,
    ) {
        assertThat(clientDerivedDetailPath())
            .describedAs("AccountServiceClient's @Path no longer produces the path this pact pins")
            .isEqualTo(EXPECTED_DETAIL_PATH)

        val raw = given().baseUri(mockServer.getUrl())
            .get(clientDerivedDetailPath()).then().statusCode(200).extract().asString()

        val detail = mapper.readValue(raw, AccountResponse::class.java)
        assertThat(detail.id).isEqualTo(UUID.fromString(PACT_DETAIL_ACCOUNT_ID))
        assertThat(detail.partyId).isEqualTo(UUID.fromString(PACT_PARTY_ID))
    }

    private fun assertClientPathMatchesContract() {
        assertThat(clientDerivedActivePath())
            .describedAs(
                "AccountServiceClient's @Path no longer produces the path this pact pins — fix the " +
                    "client or update EXPECTED_ACTIVE_PATH *and* re-verify against account-service",
            )
            .isEqualTo(EXPECTED_ACTIVE_PATH)
    }

    private companion object {
        /** The provider's NEGATIVE_AUTH_STATE, served by its NegativeAuth provider class. */
        const val NEGATIVE_AUTH_STATE = "no valid M2M identity is presented"

        const val CONSUMER = "openbank-interest-service"
        const val PROVIDER = "openbank-account-service"

        /** The client's @DefaultValue — what an accrual run asks for when it passes no limit. */
        const val PAGE_LIMIT = 100

        /** LITERAL, retyped from account-service's `AccountResource` — never derived from the client. */
        const val EXPECTED_ACTIVE_PATH = "/api/v1/accounts/active"

        fun clientDerivedActivePath(): String {
            val base = AccountsApi::class.java.getAnnotation(Path::class.java).value
            val method = AccountsApi::class.java.methods
                .single { it.name == "listActiveAccounts" }
                .getAnnotation(Path::class.java).value
            return base + method
        }

        /** AccountPactFolderProviderVerificationTest's ACCOUNT_ID, a CZK CURRENT account. */
        const val PACT_ACCOUNT_ID = "11111111-2222-4333-8444-555555555555"

        /** LITERAL, retyped from account-service's `AccountResource` — never derived from the client. */
        const val EXPECTED_BALANCE_PATH = "/api/v1/accounts/$PACT_ACCOUNT_ID/balance"

        fun clientDerivedBalancePath(): String {
            val base = AccountsApi::class.java.getAnnotation(Path::class.java).value
            val method = AccountsApi::class.java.methods.single { it.name == "getAccountBalance" }
                .getAnnotation(Path::class.java).value
            return (base + method).replace("{accountId}", PACT_ACCOUNT_ID)
        }

        /** The party the tax-resolution chain continues into (party-service's pact fixture). */
        const val PACT_PARTY_ID = "61000000-0000-0000-0000-000000000061"

        const val PACT_DETAIL_ACCOUNT_ID = "60000000-0000-0000-0000-000000000060"

        /** LITERAL, retyped from account-service's `AccountResource` — never derived from the client. */
        const val EXPECTED_DETAIL_PATH = "/api/v1/accounts/$PACT_DETAIL_ACCOUNT_ID"

        fun clientDerivedDetailPath(): String {
            val base = AccountsApi::class.java.getAnnotation(Path::class.java).value
            val method = AccountsApi::class.java.methods.single { it.name == "getAccount" }
                .getAnnotation(Path::class.java).value
            return (base + method).replace("{accountId}", PACT_DETAIL_ACCOUNT_ID)
        }
    }
}
