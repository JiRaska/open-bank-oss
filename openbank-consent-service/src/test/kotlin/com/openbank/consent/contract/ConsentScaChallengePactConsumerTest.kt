// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Consumer-driven contract for the SCA challenge lookup consent-service makes when validating
 * a consent authorization ([com.openbank.consent.infrastructure.client.ResilientScaChallengeClient],
 * ADR-0063 P2 Batch B). The consumer fetches GET /api/v1/sca/challenges/{id} and reads
 * {id, partyId, purpose, status}. The provider verification is in ScaPactProviderVerificationTest
 * (sca-service).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-sca-service", pactVersion = PactSpecVersion.V3)
class ConsentScaChallengePactConsumerTest {

    // Fixed UUID — must match the @State seed in ScaPactProviderVerificationTest.
    private val challengeId = "99999999-9999-9999-9999-999999999999"
    private val unknownChallengeId = "00000000-0000-4000-8000-0000000015a6"
    private val boundChallengeId = "99999999-9999-9999-9999-9999999915a6"

    @Pact(consumer = "openbank-consent-service", provider = "openbank-sca-service")
    fun getScaChallengePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a PENDING SCA challenge exists")
        .uponReceiving("GET SCA challenge by id")
        .path("/api/v1/sca/challenges/$challengeId")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("id")
                o.uuid("partyId")
                // stringValue, NOT stringType (issue #2425): both are closed vocabularies fixed
                // by the provider state — "a PENDING SCA challenge exists" names the status
                // outright, and sca-service's @State handler seeds purpose = CONSENT_GRANT.
                // consent-service branches on both: `status` decides whether the consent may be
                // activated at all, and `purpose` is what stops an SCA challenge raised for a
                // PAYMENT from being spent to grant a consent. A type matcher accepted any
                // string for either, so the replay was asked nothing about the values.
                o.stringValue("purpose", "CONSENT_GRANT")
                o.stringValue("status", "PENDING")
            }.build(),
        )
        .toPact()

    /** An unknown challenge activates nothing: consent-service turns this 404 into its own refusal. */
    @Pact(consumer = "openbank-consent-service", provider = "openbank-sca-service")
    fun getUnknownChallengePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no SCA challenge exists for the id")
        .uponReceiving("GET an unknown SCA challenge")
        .path("/api/v1/sca/challenges/$unknownChallengeId")
        .method("GET")
        .willRespondWith()
        .status(404)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "getUnknownChallengePact")
    fun `an unknown challenge is a 404`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).get("/api/v1/sca/challenges/$unknownChallengeId").then().statusCode(404)
    }

    /** #15016: activation compares `approvalRequestId` with the consent, so its exact value is the contract. */
    @Pact(consumer = "openbank-consent-service", provider = "openbank-sca-service")
    fun getBoundChallengePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a COMPLETED SCA challenge signed for a third-party consent exists")
        .uponReceiving("GET SCA challenge signed for a third-party consent")
        .path("/api/v1/sca/challenges/$boundChallengeId")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("id")
                o.uuid("partyId")
                o.stringValue("purpose", "CONSENT_GRANT")
                o.stringValue("status", "COMPLETED")
                o.stringValue("approvalRequestId", "psd2-consent:77777777-7777-7777-7777-777777777777")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "getBoundChallengePact")
    fun `getChallenge returns the object the PSU signed for`(mockServer: MockServer) {
        val body = given()
            .baseUri(mockServer.getUrl())
            .get("/api/v1/sca/challenges/$boundChallengeId")
            .then()
            .statusCode(200)
            .extract().jsonPath()

        assertThat(body.getString("approvalRequestId")).startsWith("psd2-consent:")
    }

    @Test
    @PactTestFor(pactMethod = "getScaChallengePact")
    fun `getChallenge returns the challenge with id, partyId, purpose and status`(mockServer: MockServer) {
        val body = given()
            .baseUri(mockServer.getUrl())
            .get("/api/v1/sca/challenges/$challengeId")
            .then()
            .statusCode(200)
            .extract().jsonPath()

        assertThat(body.getString("id")).isNotBlank()
        assertThat(body.getString("partyId")).isNotBlank()
        assertThat(body.getString("purpose")).isNotBlank()
        assertThat(body.getString("status")).isNotBlank()
    }
}
