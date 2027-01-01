// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.infrastructure.client.AccountDto
import com.openbank.sepa.infrastructure.client.AccountErrorDto
import com.openbank.sepa.infrastructure.client.AccountServiceRestClient
import com.openbank.sepa.infrastructure.client.PaymentLimitRestClient
import com.openbank.sepa.infrastructure.client.ReserveLimitRequest
import com.openbank.sepa.infrastructure.client.toStandingLookup
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.util.UUID

/**
 * Consumer contract for the account-service read before a submission (ADR-0374 step 1). Without
 * `standing.mayDebit` every SEPA payment would wait, so the field is pinned here.
 *
 * The expected path is a LITERAL; only the outgoing request is read off the client's `@Path`. A wrong path
 * is caught by the provider replay on the pull request: account-service's
 * `AccountPactFolderProviderVerificationTest` and, for the 401, `AccountNegativeAuthProviderVerificationTest`.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class AccountStandingPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountWithStandingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET the debtor account with its standing before a SEPA payment is submitted")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("id", UUID.fromString(ACCOUNT_ID))
                o.uuid("partyId", UUID.fromString(OWNER_PARTY_ID))
                o.stringType("status", "ACTIVE")
                o.`object`("standing") { s -> s.booleanValue("mayDebit", true) }
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountMissingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no account exists for the requested account")
        .uponReceiving("GET the standing of a SEPA debtor account that does not exist")
        .path("/api/v1/accounts/$MISSING_ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { o -> o.stringValue("code", "ACCOUNT_NOT_FOUND") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountUnauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("GET the SEPA debtor account with its standing with no M2M identity is refused")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitWrongCurrencyPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("POST a SEPA payment limit reservation in EUR on a CZK account")
        .method("POST")
        .path("/api/v1/accounts/$ACCOUNT_ID/payment-limit-reservations")
        .headers(mapOf("Content-Type" to "application/json", "Idempotency-Key" to PAYMENT))
        .body(
            newJsonBody { body ->
                body.stringValue("paymentId", PAYMENT)
                body.numberValue("amount", BigDecimal("12.34"))
                body.stringValue("currency", "EUR")
            }.build(),
        )
        .willRespondWith()
        .status(422)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { body -> body.stringValue("code", "PAYMENT_LIMIT_CURRENCY") }.build())
        .toPact()

    /**
     * The refusal half (ADR-0279 #3): with no M2M identity the call must answer 401 before the
     * handler runs. Replayed by `AccountNegativeAuthProviderVerificationTest`, which boots the
     * provider without a test identity; the positive twin filters this state out because its
     * class-level `@TestSecurity` would authenticate the replay and answer the currency refusal.
     */
    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitMissingIdentityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("POST a SEPA payment limit reservation with no M2M identity is refused")
        .method("POST")
        .path("/api/v1/accounts/$ACCOUNT_ID/payment-limit-reservations")
        .headers(mapOf("Content-Type" to "application/json", "Idempotency-Key" to PAYMENT))
        .body(
            newJsonBody { body ->
                body.stringValue("paymentId", PAYMENT)
                body.numberValue("amount", BigDecimal("12.34"))
                body.stringValue("currency", "EUR")
            }.build(),
        )
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "accountWithStandingPact")
    fun `the account lookup carries the standing the rail decides on`(mockServer: MockServer) {
        val body = get(mockServer, ACCOUNT_ID).then().statusCode(200).extract().asString()

        val lookup = mapper.readValue(body, AccountDto::class.java).toStandingLookup(UUID.fromString(ACCOUNT_ID))

        assertThat(lookup).isEqualTo(AccountStandingLookup.Known(mayDebit = true))
    }

    @Test
    @PactTestFor(pactMethod = "accountMissingPact")
    fun `an unknown debtor account answers 404 with its code`(mockServer: MockServer) {
        val body = get(mockServer, MISSING_ACCOUNT_ID).then().statusCode(404).extract().asString()
        assertThat(mapper.readValue(body, AccountErrorDto::class.java).code).isEqualTo("ACCOUNT_NOT_FOUND")
    }

    @Test
    @PactTestFor(pactMethod = "accountUnauthenticatedPact")
    fun `a lookup with no identity is refused with 401`(mockServer: MockServer) {
        get(mockServer, ACCOUNT_ID).then().statusCode(401)
    }

    @Test
    @PactTestFor(pactMethod = "limitWrongCurrencyPact")
    fun `a different account currency gives a recognised refusal`(server: MockServer) {
        val path = PaymentLimitRestClient::class.java.getAnnotation(Path::class.java).value
        val request = ReserveLimitRequest(UUID.fromString(PAYMENT), BigDecimal("12.34"), "EUR")
        val response = given()
            .baseUri(server.getUrl())
            .contentType("application/json")
            .header("Idempotency-Key", request.paymentId.toString())
            .body(request)
            .post(path, ACCOUNT_ID)
        assertThat(response.statusCode).isEqualTo(422)
        assertThat(response.jsonPath().getString("code")).isEqualTo("PAYMENT_LIMIT_CURRENCY")
    }

    @Test
    @PactTestFor(pactMethod = "limitMissingIdentityPact")
    fun `a reservation with no identity is refused with 401, never reserved`(server: MockServer) {
        val path = PaymentLimitRestClient::class.java.getAnnotation(Path::class.java).value
        val request = ReserveLimitRequest(UUID.fromString(PAYMENT), BigDecimal("12.34"), "EUR")
        val response = given()
            .baseUri(server.getUrl())
            .contentType("application/json")
            .header("Idempotency-Key", request.paymentId.toString())
            .body(request)
            .post(path, ACCOUNT_ID)
        assertThat(response.statusCode).isEqualTo(401)
    }

    private fun get(mockServer: MockServer, accountId: String) = given().baseUri(mockServer.getUrl())
        .accept("application/json")
        .get(accountPathOnClient(accountId))

    /** The path the REAL client would call, read off its JAX-RS annotations. */
    private fun accountPathOnClient(accountId: String): String {
        val root = AccountServiceRestClient::class.java.getAnnotation(Path::class.java).value
        val method = AccountServiceRestClient::class.java.methods.single { it.name == "getById" }
        return (root + method.getAnnotation(Path::class.java).value).replace("{accountId}", accountId)
    }

    private companion object {
        const val CONSUMER = "openbank-sepa-payment"
        const val PROVIDER = "openbank-account-service"

        /** Must match AccountPactFolderProviderVerificationTest's ACCOUNT_ID / OWNER_PARTY_ID. */
        const val ACCOUNT_ID = "11111111-2222-4333-8444-555555555555"
        const val OWNER_PARTY_ID = "66666666-7777-4888-8999-aaaaaaaaaaaa"

        /** Never seeded on the provider side: the 404 leg leans on that. */
        const val MISSING_ACCOUNT_ID = "7d7d7d7d-0000-4000-8000-7d7d7d7d7d7d"

        const val PAYMENT = "b2b2b2b2-0000-4000-8000-000000000001"

        // The rail's REST client ignores the fields it does not read; so must this test.
        private val mapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }
}
