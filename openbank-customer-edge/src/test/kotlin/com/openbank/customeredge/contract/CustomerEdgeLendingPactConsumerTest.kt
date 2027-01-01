// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonArray
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.NetWorthComposer
import com.openbank.customeredge.infrastructure.rest.PartyMergeResolver
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.time.Clock
import java.util.Optional
import java.util.UUID

/**
 * Consumer contract for the customer's request for human review of an automated lending decline, and
 * for the loan list that [NetWorthComposer] reads what the customer still owes from.
 * The real [CustomerEdgeResource], [NetWorthComposer] and [UpstreamClient] send the requests; every expected path is a
 * LITERAL, so it cannot move together with the edge's own path.
 *
 * A wrong path or a wrong caller is only caught by the provider replay:
 * `LendingLoanBookPactProviderVerificationTest` in openbank-lending-service (`@PactFolder`, every PR).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-lending-service", pactVersion = PactSpecVersion.V3)
class CustomerEdgeLendingPactConsumerTest {
    private lateinit var tokenStub: HttpServer

    @BeforeEach
    fun startTokenStub() {
        tokenStub = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/protocol/openid-connect/token") { exchange ->
                val bytes = """{"access_token":"pact-token","expires_in":300}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    }

    @AfterEach
    fun stopTokenStub() = tokenStub.stop(0)

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-lending-service")
    fun requestReview(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(ENGINE_DECLINED_STATE)
        .uponReceiving("POST the applicant's request for human review of an engine decline")
        .path("/api/v1/lending/intake/applications/0190a4c0-0000-7000-8000-0000000a0002/decline-review")
        .method("POST")
        .headers(requestHeaders(PARTY_ID))
        .body(newJsonBody { }.build())
        .willRespondWith()
        .status(HTTP_CREATED)
        .body(
            newJsonBody { review ->
                review.uuid("id", UUID.fromString(REVIEW_ID))
                review.stringValue("applicationId", APPLICATION_ID)
                review.stringValue("status", "REQUESTED")
                review.stringType("requestedAt", "2026-12-01T10:00:00Z")
            }.build(),
        )
        .toPact()

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-lending-service")
    fun requestReviewOfForeignApplication(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(ENGINE_DECLINED_STATE)
        .uponReceiving("POST a request for human review of another party's engine decline")
        .path("/api/v1/lending/intake/applications/0190a4c0-0000-7000-8000-0000000a0002/decline-review")
        .method("POST")
        .headers(requestHeaders(OTHER_PARTY_ID))
        .body(newJsonBody { }.build())
        .willRespondWith()
        .status(HTTP_NOT_FOUND)
        // The edge tells a foreign application from a missing route by this text, so it is matched exactly.
        .body(newJsonBody { refusal -> refusal.stringValue("error", "application not found") }.build())
        .toPact()

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-lending-service")
    fun requestReviewWithoutIdentity(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NO_IDENTITY_STATE)
        .uponReceiving("POST a request for human review of an engine decline with no M2M identity")
        .path("/api/v1/lending/intake/applications/0190a4c0-0000-7000-8000-0000000a0002/decline-review")
        .method("POST")
        .headers(requestHeaders(PARTY_ID))
        .body(newJsonBody { }.build())
        .willRespondWith()
        .status(HTTP_UNAUTHORIZED)
        .toPact()

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-lending-service")
    fun listLoansOfParty(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(BORROWER_STATE)
        .uponReceiving("GET the loans of a party with what is still owed on each")
        .path("/api/v1/lending/loans")
        .query("partyId=0190a4c0-0000-7000-8000-0000000c0001")
        .method("GET")
        .willRespondWith()
        .status(HTTP_OK)
        .body(
            newJsonArray { loans ->
                loans.`object` { loan ->
                    loan.stringMatcher("contractNumber", "UV-[0-9]{4}-[0-9]{6,}", "UV-2020-000001")
                    loan.`object`("outstandingPrincipal") { owed ->
                        // Exact: 3000.00 was lent, and only the unpaid part may reach the customer's total.
                        owed.numberValue("amount", BigDecimal("2009.95"))
                        owed.`object`("currency") { currency -> currency.stringValue("code", "CZK") }
                    }
                }
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "listLoansOfParty")
    fun `net worth subtracts what the party still owes`(mockServer: MockServer) {
        val netWorth = NetWorthComposer().apply {
            upstream = upstreamClient()
            objectMapper = ObjectMapper()
            clock = Clock.systemUTC()
            lendingServiceUrl = mockServer.getUrl()
            // Only lending answers here; the other branches are not this contract's subject.
            accountServiceUrl = NOBODY
            balanceServiceUrl = NOBODY
            wealthServiceUrl = NOBODY
            partyServiceUrl = NOBODY
        }.compose(UUID.fromString(BORROWER_ID))

        val loans = netWorth.path("branches").single { it.path("branch").asText() == "LOANS" }
        assertThat(loans.path("status").asText()).isEqualTo("AVAILABLE")
        val leaf = loans.path("leaves").single()
        assertThat(leaf.path("amount").decimalValue()).isEqualByComparingTo("2009.95")
        assertThat(leaf.path("currency").asText()).isEqualTo("CZK")
        assertThat(leaf.path("label").asText()).isEqualTo("UV-2020-000001")
    }

    @Test
    @PactTestFor(pactMethod = "requestReview")
    fun `the edge requests a review for the authenticated party and returns the review`(mockServer: MockServer) {
        val response = resource(mockServer, PARTY_ID)
            .requestLoanDeclineReview(UUID.fromString(APPLICATION_ID), IDEMPOTENCY_KEY)

        assertThat(response.status).isEqualTo(HTTP_CREATED)
        val review = ObjectMapper().readTree(response.entity.toString())
        assertThat(review.path("applicationId").asText()).isEqualTo(APPLICATION_ID)
        assertThat(review.path("status").asText()).isEqualTo("REQUESTED")
    }

    @Test
    @PactTestFor(pactMethod = "requestReviewOfForeignApplication")
    fun `the edge passes on the 404 for an application of another party`(mockServer: MockServer) {
        val response = resource(mockServer, OTHER_PARTY_ID)
            .requestLoanDeclineReview(UUID.fromString(APPLICATION_ID), IDEMPOTENCY_KEY)

        assertThat(response.status).isEqualTo(HTTP_NOT_FOUND)
    }

    @Test
    @PactTestFor(pactMethod = "requestReviewWithoutIdentity")
    fun `the provider answers 401 UNAUTHORIZED to a caller with no identity`(mockServer: MockServer) {
        val connection = URI(
            "${mockServer.getUrl()}/api/v1/lending/intake/applications/$APPLICATION_ID/decline-review",
        ).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        requestHeaders(PARTY_ID).forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.doOutput = true
        connection.outputStream.use { it.write("{}".toByteArray()) }

        assertThat(connection.responseCode).isEqualTo(HTTP_UNAUTHORIZED)
    }

    private fun upstreamClient() = UpstreamClient().apply {
        tlsConfigurationName = Optional.empty()
        tokenEndpointBase = "http://127.0.0.1:${tokenStub.address.port}"
        clientId = "openbank-edge"
        clientSecret = "pact"
        tlsTrustCertificateFile = Optional.empty()
    }

    private fun resource(mockServer: MockServer, partyId: String): CustomerEdgeResource = CustomerEdgeResource(
        upstreamClient(),
        mockk(relaxed = true),
        inMemoryPaymentSessionStore(),
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ).apply {
        objectMapper = ObjectMapper()
        jwt = mockk<JsonWebToken> {
            every { getClaim<String>("party_id") } returns partyId
            every { subject } returns partyId
        }
        partyMergeResolver = mockk<PartyMergeResolver> {
            every { resolve(any()) } answers { firstArg() }
        }
        lendingServiceUrl = mockServer.getUrl()
    }

    private companion object {
        const val ENGINE_DECLINED_STATE = "an engine-declined application of the pact customer has no review yet"
        const val BORROWER_STATE = "the pact borrower still owes 2009.95 CZK of a 3000.00 CZK loan"
        const val BORROWER_ID = "0190a4c0-0000-7000-8000-0000000c0001"
        const val NOBODY = "http://127.0.0.1:1"
        const val NO_IDENTITY_STATE = "no valid identity is presented"
        const val APPLICATION_ID = "0190a4c0-0000-7000-8000-0000000a0002"
        const val PARTY_ID = "0190a4c0-0000-7000-8000-0000000c0002"
        const val OTHER_PARTY_ID = "0190a4c0-0000-7000-8000-0000000c0003"
        const val REVIEW_ID = "0190a4c0-0000-7000-8000-0000000d0002"
        const val IDEMPOTENCY_KEY = "decline-review-pact"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_NOT_FOUND = 404

        fun requestHeaders(partyId: String) = mapOf(
            "Content-Type" to "application/json",
            "X-Customer-Party-Id" to partyId,
            "Idempotency-Key" to IDEMPOTENCY_KEY,
        )
    }
}
