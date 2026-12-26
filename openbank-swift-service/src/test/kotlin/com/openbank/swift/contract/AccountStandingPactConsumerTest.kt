// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.infrastructure.client.AccountServiceClient
import com.openbank.swift.infrastructure.client.AccountStandingResponse
import com.openbank.swift.infrastructure.client.toDebtorStanding
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/**
 * Consumer contract for the account read made right before an MT103 release (#15724). If the
 * provider stopped sending `id`, `status` or `standing.mayDebit`, no MT103 would ever be sent. An
 * unknown account must answer 404 with the code `ACCOUNT_NOT_FOUND`: a bare 404 is no answer.
 *
 * The expected path is a literal; only the outgoing request is read off the client's `@Path`. A
 * wrong path is caught by the provider replay on a pull request:
 * `AccountPactFolderProviderVerificationTest` (200, 404) and
 * `AccountNegativeAuthProviderVerificationTest` (401).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class AccountStandingPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountWithStandingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET the ordering customer's account with its standing before an MT103 is released")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("id", ACCOUNT_ID)
                o.stringValue("status", "ACTIVE")
                o.`object`("standing") { s -> s.booleanValue("mayDebit", true) }
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountMissingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no account exists for the requested account")
        .uponReceiving("GET the standing of an ordering customer's account that does not exist")
        .path("/api/v1/accounts/$MISSING_ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { o -> o.stringValue("code", "ACCOUNT_NOT_FOUND") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountUnauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("GET the ordering customer's account with no M2M identity is refused")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "accountWithStandingPact")
    fun `the account answer carries what the release decision reads`(mockServer: MockServer) {
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(pathOnClient(ACCOUNT_ID)).then().statusCode(200).extract().asString()
        val answer = jacksonObjectMapper().readValue(body, AccountStandingResponse::class.java)
        assertThat(answer.toDebtorStanding(UUID.fromString(ACCOUNT_ID))).isEqualTo(DebtorStanding.ALLOWED)
    }

    @Test
    @PactTestFor(pactMethod = "accountMissingPact")
    fun `an unknown account answers 404 with ACCOUNT_NOT_FOUND`(mockServer: MockServer) {
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(pathOnClient(MISSING_ACCOUNT_ID)).then().statusCode(404).extract().asString()
        assertThat(jacksonObjectMapper().readTree(body).path("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND")
    }

    @Test
    @PactTestFor(pactMethod = "accountUnauthenticatedPact")
    fun `a read with no identity is refused with 401`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(pathOnClient(ACCOUNT_ID)).then().statusCode(401)
    }

    /** The path the real client calls, read off its JAX-RS annotations. */
    private fun pathOnClient(accountId: String): String {
        val root = AccountServiceClient::class.java.getAnnotation(Path::class.java).value
        val method = AccountServiceClient::class.java.methods.single { it.name == "getById" }
        return (root + method.getAnnotation(Path::class.java).value).replace("{accountId}", accountId)
    }

    private companion object {
        const val CONSUMER = "openbank-swift-service"
        const val PROVIDER = "openbank-account-service"

        /** Must match account-service's `AccountNegativeAuthProviderVerificationTest`. */
        const val NEGATIVE_AUTH_STATE = "no valid M2M identity is presented"

        /** Must match `AccountPactFolderProviderVerificationTest`'s seeded ACTIVE account. */
        const val ACCOUNT_ID = "11111111-2222-4333-8444-555555555555"

        /** Never seeded on the provider side. */
        const val MISSING_ACCOUNT_ID = "7d7d7d7d-0000-4000-8000-7d7d7d7d7d7d"
    }
}
