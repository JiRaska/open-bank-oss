// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.account.infrastructure.client.CourtNoticeVerificationDto
import com.openbank.account.infrastructure.client.LegalProcessRestClient
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/** The provider replays all interactions from `pacts/` against the real legal-process resource. */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-legal-process-service", pactVersion = PactSpecVersion.V3)
class LegalProcessCourtNoticePactConsumerTest {
    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun verifiedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a signed court notice is attested for the requested debtor")
        .uponReceiving("GET verified court-notice evidence")
        .path(PATH)
        .query(QUERY)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json", "Cache-Control" to "no-store"))
        .body(
            newJsonBody { body ->
                body.stringValue("verification", "VERIFIED")
                body.stringType("evidenceVersion", EVIDENCE_VERSION)
            }.build(),
        )
        .toPact()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun unverifiedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no signed court notice is attested for the requested debtor")
        .uponReceiving("GET unverified court-notice evidence")
        .path(PATH)
        .query(MISSING_QUERY)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json", "Cache-Control" to "no-store"))
        .body(
            newJsonBody { body ->
                body.stringValue("verification", "UNVERIFIED")
                body.nullValue("evidenceVersion")
            }.build(),
        )
        .toPact()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun forbiddenPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the caller is not the account service")
        .uponReceiving("GET court-notice evidence with a denied caller identity")
        .path(PATH)
        .query(QUERY)
        .method("GET")
        .willRespondWith()
        .status(403)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "verifiedPact")
    fun `verified response carries an opaque evidence version`(server: MockServer) {
        val response = verify(server)

        assertThat(response.verification).isEqualTo("VERIFIED")
        assertThat(response.evidenceVersion).isEqualTo(EVIDENCE_VERSION)
    }

    @Test
    @PactTestFor(pactMethod = "unverifiedPact")
    fun `unverified response carries no usable evidence version`(server: MockServer) {
        val response = verify(server, MISSING_MESSAGE)

        assertThat(response.verification).isEqualTo("UNVERIFIED")
        assertThat(response.evidenceVersion).isNull()
    }

    @Test
    @PactTestFor(pactMethod = "forbiddenPact")
    fun `a denied caller identity receives no evidence`(server: MockServer) {
        given().baseUri(server.getUrl())
            .queryParam("sourceMessageId", MESSAGE)
            .queryParam("courtReference", REFERENCE)
            .queryParam("debtorPartyId", DEBTOR)
            .get(PATH)
            .then().statusCode(403)
    }

    private fun verify(server: MockServer, message: String = MESSAGE): CourtNoticeVerificationDto {
        val path = LegalProcessRestClient::class.java.getAnnotation(jakarta.ws.rs.Path::class.java).value
        assertThat(path).isEqualTo(PATH)
        val body = given().baseUri(server.getUrl())
            .queryParam("sourceMessageId", message)
            .queryParam("courtReference", REFERENCE)
            .queryParam("debtorPartyId", DEBTOR)
            .get(path)
            .then().statusCode(200).header("Cache-Control", "no-store")
            .extract().body().asString()
        return jacksonObjectMapper().readValue(body)
    }

    private companion object {
        const val PATH = "/api/v1/internal/court-notice-verification"
        const val MESSAGE = "10000001"
        const val REFERENCE = "REF-PACT"
        const val MISSING_MESSAGE = "10000002"
        const val EVIDENCE_VERSION = "v1:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val DEBTOR: UUID = UUID.fromString("b7300000-0000-4000-8000-000000000071")
        val QUERY = "sourceMessageId=$MESSAGE&courtReference=$REFERENCE&debtorPartyId=$DEBTOR"
        val MISSING_QUERY = "sourceMessageId=$MISSING_MESSAGE&courtReference=$REFERENCE&debtorPartyId=$DEBTOR"
    }
}
