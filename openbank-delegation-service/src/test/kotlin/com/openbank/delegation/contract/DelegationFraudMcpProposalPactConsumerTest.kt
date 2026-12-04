// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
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

/**
 * ADR-0384 D5: the shadow fraud assessment delegation-service requests at MCP proposal approval
 * ([com.openbank.delegation.infrastructure.client.FraudProposalAssessmentClient]).
 *
 * `verdict` is pinned to the four verdicts the gate accepts by regex, not by type: a fifth value
 * (or `UNKNOWN`) would be recorded as MALFORMED_RESPONSE, a silent loss of every assessment, so the
 * provider replay must fail first. Expected path is a LITERAL; only the request is reflected off
 * the client's `@Path` ([ClientRoute]).
 *
 * Provider replay: `FraudPactFolderProviderVerificationTest` (`@PactFolder`, every PR).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-fraud-service", pactVersion = PactSpecVersion.V3)
class DelegationFraudMcpProposalPactConsumerTest {

    private companion object {
        const val REQUEST = """
            {"proposalId":"7a1c0000-0000-4000-8000-000000000384","partyId":"7a1c0000-0000-4000-8000-000000000001",
             "debtorAccountId":"7a1c0000-0000-4000-8000-000000000002","mcpClientId":"pact-mcp-client",
             "amount":120.00,"currency":"EUR","counterparty":{"scheme":"IBAN","value":"CZ6508000000192000145399"},
             "connectedAt":"2026-12-01T09:00:00Z","proposedAt":"2026-12-02T09:00:00Z","keyNovel":false,"synthetic":true}
        """
        const val MALFORMED = """
            {"proposalId":"7a1c0000-0000-4000-8000-000000000385","partyId":"7a1c0000-0000-4000-8000-000000000001",
             "debtorAccountId":"7a1c0000-0000-4000-8000-000000000002","mcpClientId":"pact-mcp-client",
             "amount":120.00,"currency":"EURO","connectedAt":"2026-12-01T09:00:00Z",
             "proposedAt":"2026-12-02T09:00:00Z","synthetic":true}
        """
    }

    @Pact(consumer = "openbank-delegation-service", provider = "openbank-fraud-service")
    fun assessMcpProposalPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the fraud scoring engine is available")
        .uponReceiving("POST a shadow assessment of a customer-approved MCP proposal")
        .path("/api/v1/fraud/score/mcp-proposal")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(REQUEST.trimIndent().replace("\n", ""))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("mode", "SHADOW")
                o.stringMatcher("verdict", "^(ALLOW|CHALLENGE|REVIEW|DECLINE)$", "ALLOW")
                o.stringType("modelVersion", "mcp-channel-rules-v1")
                o.integerType("score", 0)
            }.build(),
        )
        .toPact()

    /**
     * Negative interaction: a request fraud-service refuses (here an invalid currency) is a 400,
     * which ProposalFraudGate records as VERDICT_UNAVAILABLE (cause ERROR), never as a verdict.
     */
    @Pact(consumer = "openbank-delegation-service", provider = "openbank-fraud-service")
    fun refusedAssessmentPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the fraud scoring engine is available")
        .uponReceiving("POST a malformed MCP proposal assessment")
        .path("/api/v1/fraud/score/mcp-proposal")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(MALFORMED.trimIndent().replace("\n", ""))
        .willRespondWith()
        .status(400)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "refusedAssessmentPact")
    fun `a malformed request is answered 400, not with a verdict`(mockServer: MockServer) {
        given()
            .baseUri(mockServer.getUrl())
            .contentType(ContentType.JSON)
            .body(MALFORMED.trimIndent().replace("\n", ""))
            .post(ClientRoute.of(FraudServiceRestClient::class.java, "assessMcpProposal"))
            .then()
            .statusCode(400)
    }

    @Test
    @PactTestFor(pactMethod = "assessMcpProposalPact")
    fun `the verdict and model version are where the client reads them`(mockServer: MockServer) {
        val body = given()
            .baseUri(mockServer.getUrl())
            .contentType(ContentType.JSON)
            .body(REQUEST.trimIndent().replace("\n", ""))
            .post(ClientRoute.of(FraudServiceRestClient::class.java, "assessMcpProposal"))
            .then()
            .statusCode(200)
            .extract().jsonPath()
        assertThat(body.getString("verdict")).isIn("ALLOW", "CHALLENGE", "REVIEW", "DECLINE")
        assertThat(body.getString("modelVersion")).isNotBlank()
        assertThat(body.getString("mode")).isEqualTo("SHADOW")
    }
}
