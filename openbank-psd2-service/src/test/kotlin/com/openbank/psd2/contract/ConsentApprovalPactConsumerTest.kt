// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.psd2.infrastructure.client.ScaConsumeRequest
import com.openbank.psd2.infrastructure.client.ScaInitiateRequest
import com.openbank.psd2.infrastructure.client.ScaLinking
import com.openbank.psd2.infrastructure.client.ScaServiceRestClient
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Consumer contract for asking the PSU to approve a consent or a payment and for spending the approval (#15016).
 *
 * `SCA_CHALLENGE_PENDING` is pinned by value: it is the only 400 psd2 reads as "not decided yet". Any other
 * code ends the consent, so a renamed one would reject consents the PSU is still looking at.
 *
 * Expected paths are LITERALS; only the outgoing ones are read off the client's `@Path` (#2290).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-sca-service", pactVersion = PactSpecVersion.V3)
class ConsentApprovalPactConsumerTest {

    private val mapper = jacksonObjectMapper()
    private val initiateBody: String =
        mapper.writeValueAsString(ScaInitiateRequest(PARTY_ID, "CONSENT_GRANT", ScaLinking(APPROVAL, APPROVAL)))
    private val consumeBody: String = mapper.writeValueAsString(ScaConsumeRequest(PARTY_ID, APPROVAL, APPROVAL))
    private val paymentInitiateBody: String = mapper.writeValueAsString(
        ScaInitiateRequest(
            PARTY_ID,
            "APPROVAL",
            ScaLinking(PAYMENT_APPROVAL, null, "250.00", "CZK", CREDITOR, "Synthetic Payee", SHA),
        ),
    )
    private val paymentConsumeBody: String = mapper.writeValueAsString(
        ScaConsumeRequest(PARTY_ID, PAYMENT_APPROVAL, null, "250.00", "CZK", CREDITOR, SHA),
    )

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun initiatePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("psd2-service may ask the PSU to approve a consent")
        .uponReceiving("POST a challenge for a third-party consent")
        .path(EXPECTED_PATH)
        .method("POST")
        .headers(JSON)
        .body(initiateBody)
        .willRespondWith()
        .status(201)
        .headers(JSON)
        .body(newJsonBody { it.stringMatcher("id", UUID_SHAPE, COMPLETED_ID) }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun approvedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a consent approval the PSU has given to psd2-service exists")
        .uponReceiving("POST consume a consent approval the PSU has given")
        .path("$EXPECTED_PATH/$COMPLETED_ID/consume")
        .method("POST")
        .headers(JSON)
        .body(consumeBody)
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(
            newJsonBody { o ->
                o.stringType("consumedAt", "2026-12-24T08:00:00Z")
                o.stringValue("status", "COMPLETED")
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun pendingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a consent approval the PSU has not decided yet exists")
        .uponReceiving("POST consume a consent approval the PSU has not decided yet")
        .path("$EXPECTED_PATH/$PENDING_ID/consume")
        .method("POST")
        .headers(JSON)
        .body(consumeBody)
        .willRespondWith()
        .status(400)
        .headers(JSON)
        .body(newJsonBody { it.stringValue("code", "SCA_CHALLENGE_PENDING") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun refusedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a consent approval the PSU has refused exists")
        .uponReceiving("POST consume a consent approval the PSU has refused")
        .path("$EXPECTED_PATH/$REFUSED_ID/consume")
        .method("POST")
        .headers(JSON)
        .body(consumeBody)
        .willRespondWith()
        .status(400)
        .headers(JSON)
        .body(newJsonBody { it.stringValue("code", "VALIDATION_ERROR") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unknownApprovalPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no third-party consent approval exists for the requested challenge id")
        .uponReceiving("POST consume a consent approval that does not exist")
        .path("$EXPECTED_PATH/$UNKNOWN_ID/consume")
        .method("POST")
        .headers(JSON)
        .body(consumeBody)
        .willRespondWith()
        .status(404)
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun paymentInitiatePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("psd2-service may ask the PSU to approve a payment")
        .uponReceiving("POST a challenge for a third-party payment")
        .path(EXPECTED_PATH)
        .method("POST")
        .headers(JSON)
        .body(paymentInitiateBody)
        .willRespondWith()
        .status(201)
        .headers(JSON)
        .body(newJsonBody { it.stringMatcher("id", UUID_SHAPE, PAYMENT_CHALLENGE_ID) }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun paymentApprovedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a payment approval the PSU has given to psd2-service exists")
        .uponReceiving("POST consume a payment approval the PSU has given")
        .path("$EXPECTED_PATH/$PAYMENT_CHALLENGE_ID/consume")
        .method("POST")
        .headers(JSON)
        .body(paymentConsumeBody)
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(
            newJsonBody { o ->
                o.stringType("consumedAt", "2026-12-24T08:00:00Z")
                o.stringValue("status", "COMPLETED")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "paymentInitiatePact")
    fun `the PSU is asked to approve the payment`(server: MockServer) {
        val id = given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(paymentInitiateBody)
            .post(BASE).then().statusCode(201).extract().path<String>("id")
        assertThat(id).isEqualTo(PAYMENT_CHALLENGE_ID)
    }

    @Test
    @PactTestFor(pactMethod = "paymentApprovedPact")
    fun `a given payment approval is spent`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(paymentConsumeBody)
            .post(consumePath(PAYMENT_CHALLENGE_ID)).then().statusCode(200)
    }

    @Test
    @PactTestFor(pactMethod = "unknownApprovalPact")
    fun `an unknown challenge cannot authorise a consent`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(consumeBody)
            .post(consumePath(UNKNOWN_ID)).then().statusCode(404)
    }

    @Test
    @PactTestFor(pactMethod = "refusedPact")
    fun `a refused approval is told from an open one`(server: MockServer) {
        val code = given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(consumeBody)
            .post(consumePath(REFUSED_ID)).then().statusCode(400).extract().path<String>("code")
        assertThat(code).isEqualTo("VALIDATION_ERROR")
    }

    @Test
    @PactTestFor(pactMethod = "initiatePact")
    fun `the PSU is asked`(server: MockServer) {
        val id = given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(initiateBody)
            .post(BASE).then().statusCode(201).extract().path<String>("id")
        assertThat(id).isEqualTo(COMPLETED_ID)
    }

    @Test
    @PactTestFor(pactMethod = "approvedPact")
    fun `a given approval is spent`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(consumeBody)
            .post(consumePath(COMPLETED_ID)).then().statusCode(200)
    }

    @Test
    @PactTestFor(pactMethod = "pendingPact")
    fun `an open approval says so`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(consumeBody)
            .post(consumePath(PENDING_ID)).then().statusCode(400)
    }

    private companion object {
        const val CONSUMER = "openbank-psd2-service"
        const val PROVIDER = "openbank-sca-service"
        const val JSON_TYPE = "application/json"
        val JSON = mapOf("Content-Type" to JSON_TYPE)
        const val UUID_SHAPE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

        /** Seeded by sca-service's `Psd2ConsentApprovalPactFixture` under these exact ids. */
        const val COMPLETED_ID = "b5016001-0000-4000-8000-000000000001"
        const val PENDING_ID = "b5016001-0000-4000-8000-000000000002"
        const val REFUSED_ID = "b5016001-0000-4000-8000-000000000003"
        const val UNKNOWN_ID = "b5016001-0000-4000-8000-000000000004"
        const val PAYMENT_CHALLENGE_ID = "b5016001-0000-4000-8000-000000000005"
        const val PARTY_ID = "b5016002-0000-4000-8000-000000000001"
        const val APPROVAL = "psd2-consent:a5016001-0000-4000-8000-000000000001"
        const val PAYMENT_APPROVAL = "psd2-payment:c5016001-0000-4000-8000-000000000001"
        const val CREDITOR = "CZ6508000000192000145981"
        val SHA = "ab".repeat(32)

        const val EXPECTED_PATH = "/api/v1/sca/challenges"

        private val BASE: String = ScaServiceRestClient::class.java.getAnnotation(Path::class.java).value
        private fun consumePath(id: String): String = BASE + ScaServiceRestClient::class.java.methods
            .single { it.name == "consume" }.getAnnotation(Path::class.java).value.replace("{id}", id)
    }
}
