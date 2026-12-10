// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.openbank.delegation.infrastructure.client.FraudServiceRestClient
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/** Consumer contract for approval evidence on the existing fraud scoring route (ADR-0384). */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-fraud-service", pactVersion = PactSpecVersion.V3)
class DelegationFraudProposalScoringPactConsumerTest {

    @Pact(consumer = "openbank-delegation-service", provider = "openbank-fraud-service")
    fun proposalScoringPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the fraud scoring engine is available")
        .uponReceiving("POST an MCP proposal for ordinary scoring with shadow evidence")
        .path(SCORE_PATH)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(REQUEST)
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { body ->
                body.stringMatcher("verdict", "^(ALLOW|CHALLENGE|REVIEW|DECLINE)$", "ALLOW")
                body.integerType("score", 0)
                body.minArrayLike("reasons", 1, PactDslJsonRootValue.stringType("baseline-allow"), 1)
                body.stringType("ruleVersion", "v4")
                body.`object`("mcpShadow") { shadow ->
                    shadow.stringMatcher("verdict", "^(ALLOW|CHALLENGE|REVIEW|DECLINE)$", "CHALLENGE")
                    shadow.integerType("score", 40)
                    shadow.minArrayLike("reasons", 1, PactDslJsonRootValue.stringType("NEW_PAYEE"), 1)
                    shadow.stringType("modelVersion", "mcp-channel-rules-v1")
                }
            }.build(),
        )
        .toPact()

    @Pact(consumer = "openbank-delegation-service", provider = "openbank-fraud-service")
    fun invalidOriginPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the fraud scoring engine is available")
        .uponReceiving("POST an MCP proposal with an invalid origin")
        .path(SCORE_PATH)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(REQUEST.replace("MCP_CLIENT_PROPOSAL", "MODEL_DREAM"))
        .willRespondWith()
        .status(400)
        .toPact()

    @Pact(consumer = "openbank-delegation-service", provider = "openbank-fraud-service")
    fun missingIdentityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("POST an MCP proposal without an M2M identity")
        .path(SCORE_PATH)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(REQUEST)
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "proposalScoringPact")
    fun `the additive shadow evidence is where the adapter reads it`(mockServer: MockServer) {
        val body = given().baseUri(mockServer.getUrl()).contentType(ContentType.JSON).body(REQUEST)
            .post(ClientRoute.of(FraudServiceRestClient::class.java, "score"))
            .then().statusCode(200).extract().jsonPath()

        assertThat(body.getString("verdict")).isIn("ALLOW", "CHALLENGE", "REVIEW", "DECLINE")
        assertThat(body.getString("mcpShadow.verdict")).isIn("ALLOW", "CHALLENGE", "REVIEW", "DECLINE")
        assertThat(body.getString("mcpShadow.modelVersion")).isNotBlank()
    }

    @Test
    @PactTestFor(pactMethod = "invalidOriginPact")
    fun `an invalid origin is a client error rather than a verdict`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).contentType(ContentType.JSON)
            .body(REQUEST.replace("MCP_CLIENT_PROPOSAL", "MODEL_DREAM"))
            .post(ClientRoute.of(FraudServiceRestClient::class.java, "score"))
            .then().statusCode(400)
    }

    @Test
    @PactTestFor(pactMethod = "missingIdentityPact")
    fun `a missing M2M identity is rejected before scoring`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).contentType(ContentType.JSON).body(REQUEST)
            .post(ClientRoute.of(FraudServiceRestClient::class.java, "score"))
            .then().statusCode(401)
    }

    private companion object {
        const val SCORE_PATH = "/api/v1/fraud/score"
        const val REQUEST = """
            {"amount":12.00,"currency":"EUR","rail":"SEPA",
             "accountId":"7a1c0000-0000-4000-8000-000000000002",
             "counterparty":{"scheme":"IBAN","value":"DE89370400440532013000"},
             "initiationMode":"CUSTOMER_PRESENT","channel":"MOBILE_APP",
             "origin":"MCP_CLIENT_PROPOSAL","originClientId":"pact-mcp-client","proposalAgeSeconds":5}
        """
    }
}
