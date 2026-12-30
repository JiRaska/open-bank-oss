// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.openbank.sepainstant.infrastructure.client.PaymentLimitRestClient
import com.openbank.sepainstant.infrastructure.client.ReserveLimitRequest
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.util.UUID

/** An EUR transfer cannot spend the provider's CZK fixture. This is a refusal, not an outage. */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class PaymentLimitPactConsumerTest {

    @Pact(consumer = "openbank-sepa-instant", provider = "openbank-account-service")
    fun wrongCurrency(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("POST a SEPA Instant payment limit reservation in EUR on a CZK account")
        .method("POST")
        .path("/api/v1/accounts/$ACCOUNT/payment-limit-reservations")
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
    @Pact(consumer = "openbank-sepa-instant", provider = "openbank-account-service")
    fun missingIdentity(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("POST a SEPA Instant payment limit reservation with no M2M identity is refused")
        .method("POST")
        .path("/api/v1/accounts/$ACCOUNT/payment-limit-reservations")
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
    @PactTestFor(pactMethod = "wrongCurrency")
    fun `a different account currency gives a recognised refusal`(server: MockServer) {
        val path = PaymentLimitRestClient::class.java.getAnnotation(Path::class.java).value
        val request = ReserveLimitRequest(UUID.fromString(PAYMENT), BigDecimal("12.34"), "EUR")
        val response = given()
            .baseUri(server.getUrl())
            .contentType("application/json")
            .header("Idempotency-Key", request.paymentId.toString())
            .body(request)
            .post(path, ACCOUNT)
        assertThat(response.statusCode).isEqualTo(422)
        assertThat(response.jsonPath().getString("code")).isEqualTo("PAYMENT_LIMIT_CURRENCY")
    }

    @Test
    @PactTestFor(pactMethod = "missingIdentity")
    fun `a reservation with no identity is refused with 401, never reserved`(server: MockServer) {
        val path = PaymentLimitRestClient::class.java.getAnnotation(Path::class.java).value
        val request = ReserveLimitRequest(UUID.fromString(PAYMENT), BigDecimal("12.34"), "EUR")
        val response = given()
            .baseUri(server.getUrl())
            .contentType("application/json")
            .header("Idempotency-Key", request.paymentId.toString())
            .body(request)
            .post(path, ACCOUNT)
        assertThat(response.statusCode).isEqualTo(401)
    }

    private companion object {
        /** The provider's NEGATIVE_AUTH_STATE, served by its NegativeAuth provider class. */
        const val NEGATIVE_AUTH_STATE = "no valid M2M identity is presented"
        const val ACCOUNT = "11111111-2222-4333-8444-555555555555"
        const val PAYMENT = "b2b2b2b2-0000-4000-8000-000000000001"
    }
}
