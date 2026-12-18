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
import com.openbank.clients.account.AccountClient
import com.openbank.clients.account.AccountHttpException
import com.openbank.clients.account.AccountLookup
import com.openbank.interest.infrastructure.client.AccountServiceClient
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.net.URI
import java.util.UUID

/**
 * Consumer-driven contract for the **accrual run's account discovery**: interest-service pages
 * `GET /api/v1/accounts/active` to find every account it accrues on (ADR-0143; issue #8345).
 *
 * Why it matters: the generated `AccountPage` binds `data` as nullable, so a renamed `data` does
 * not fail loudly — the run simply finds zero accounts, or stops after the first page, and accrues
 * nothing. That is the quiet failure this contract turns into a red build (the adapter throws on a
 * page whose rows miss a field, but only if a row arrives at all). Each account row binds `id`,
 * `productId`, `accountType` and `currencyCode` non-null.
 *
 * It also covers the client's other two reads, `GET /api/v1/accounts/{id}/balance` (the per-account
 * booked-balance read) and `GET /api/v1/accounts/{id}` (the account detail the ADR-0339 B
 * tax-profile resolution chains account→partyId on). Generated `AccountBalanceResponse` binds every
 * field nullable, so a renamed `currentBalance` arrives as null and the run accrues on nothing; the
 * provider state seeds the account and gives account-service's in-memory balance port a CZK
 * balance for it. All reads live in this one class because `pact.writer.overwrite=true` makes each
 * test class rewrite the whole interest-service -> account-service pact file.
 *
 * Every request goes through the real generated [AccountServiceClient] proxy and the production
 * [AccountClient] facade. The pact's expected path remains a LITERAL (CLAUDE.md "Contract tests",
 * #2290), so the generated annotations, HTTP transport, response classification and DTO mapping are
 * all exercised against the mock provider rather than bypassed with RestAssured and a second mapper.
 */
@QuarkusTest
@TestProfile(ActiveAccountsPactConsumerTest.NoPersistenceProfile::class)
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class ActiveAccountsPactConsumerTest {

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
                // Wire reality for the first page of this provider state: hasNextPage false and
                // NO nextCursor key (the seed holds a single page; #18774 made the endpoint echo
                // real pagination instead of example values). Pinning a cursor the provider does
                // not send fails provider verification — the value is an example, not a contract.
                o.`object`("pagination") { p ->
                    p.integerType("limit", PAGE_LIMIT)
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
        assertAccountHttpStatus(401) {
            withClient(mockServer) { client ->
                client.listActiveAccounts(PAGE_LIMIT, null).await().indefinitely()
            }
        }
    }

    @Test
    @PactTestFor(pactMethod = "activeAccountsPact")
    fun `a page of active accounts binds with rows and a pagination flag the run can follow`(mockServer: MockServer) {
        val page = withClient(mockServer) { client ->
            client.listActiveAccounts(PAGE_LIMIT, null).await().indefinitely()
        }

        // Non-empty is the assertion that matters: the generated DTO binds a renamed `data` as
        // null, which the adapter reads as an empty page — the silent zero-accrual run this
        // contract exists for.
        assertThat(page.data).isNotEmpty()
        assertThat(page.data!!.first().accountType).isNotBlank()
        // The provider state fits on one page, so the run must stop here.
        assertThat(page.pagination?.limit).isEqualTo(PAGE_LIMIT)
        assertThat(page.pagination?.hasNextPage).isFalse()
        assertThat(page.pagination?.nextCursor).isNull()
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
        assertAccountHttpStatus(401) {
            withClient(mockServer) { client ->
                client.getAccountBalance(UUID.fromString(PACT_ACCOUNT_ID)).await().indefinitely()
            }
        }
    }

    @Test
    @PactTestFor(pactMethod = "accountBalancePact")
    fun `the balance binds into AccountBalanceResponse with the three fields the run reads`(mockServer: MockServer) {
        val balance = withClient(mockServer) { client ->
            client.getAccountBalance(UUID.fromString(PACT_ACCOUNT_ID)).await().indefinitely()
        }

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
    fun `the account detail binds into AccountResponse with the partyId the tax resolution chains on`(
        mockServer: MockServer,
    ) {
        val detail = withClient(mockServer) { client ->
            client.getAccount(UUID.fromString(PACT_DETAIL_ACCOUNT_ID)).await().indefinitely()
        }

        assertThat(detail).isInstanceOfSatisfying(AccountLookup.Found::class.java) { found ->
            assertThat(found.account.id).isEqualTo(UUID.fromString(PACT_DETAIL_ACCOUNT_ID))
            assertThat(found.account.partyId).isEqualTo(UUID.fromString(PACT_PARTY_ID))
        }
    }

    private fun <T> withClient(mockServer: MockServer, block: (AccountClient) -> T): T {
        val api = QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI.create(mockServer.getUrl()))
            .build(AccountServiceClient::class.java)
        return try {
            block(AccountClient(api))
        } finally {
            (api as AutoCloseable).close()
        }
    }

    private fun assertAccountHttpStatus(status: Int, call: () -> Any?) {
        assertThatThrownBy {
            call()
            Unit
        }
            .isInstanceOfSatisfying(AccountHttpException::class.java) { failure ->
                assertThat(failure.status).isEqualTo(status)
            }
    }

    class NoPersistenceProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.flyway.migrate-at-start" to "false",
        )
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

        /** AccountPactFolderProviderVerificationTest's ACCOUNT_ID, a CZK CURRENT account. */
        const val PACT_ACCOUNT_ID = "11111111-2222-4333-8444-555555555555"

        /** LITERAL, retyped from account-service's `AccountResource` — never derived from the client. */
        const val EXPECTED_BALANCE_PATH = "/api/v1/accounts/$PACT_ACCOUNT_ID/balance"

        /** The party the tax-resolution chain continues into (party-service's pact fixture). */
        const val PACT_PARTY_ID = "61000000-0000-0000-0000-000000000061"

        const val PACT_DETAIL_ACCOUNT_ID = "60000000-0000-0000-0000-000000000060"

        /** LITERAL, retyped from account-service's `AccountResource` — never derived from the client. */
        const val EXPECTED_DETAIL_PATH = "/api/v1/accounts/$PACT_DETAIL_ACCOUNT_ID"
    }
}
