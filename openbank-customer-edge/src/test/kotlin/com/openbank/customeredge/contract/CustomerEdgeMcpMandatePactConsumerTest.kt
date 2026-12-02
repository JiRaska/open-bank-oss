// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.openbank.customeredge.infrastructure.rest.CustomerMcpMandateResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.HttpHeaders
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Consumer-driven contract for customer-edge's ADR-0400 calls to delegation-service: read a grant's
 * spending mandate, narrow it (no SCA), and end one account's scope earlier.
 *
 * The request side is produced by the REAL [CustomerMcpMandateResource] through the REAL
 * [UpstreamClient]; every expected path is a LITERAL (#2290), so a wrong route reddens the provider
 * replay — delegation-service's `DelegationProposalPactFolderProviderVerificationTest`, whose
 * `@State` handlers seed the fixed grant and mandate named here.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-delegation-service", pactVersion = PactSpecVersion.V3)
class CustomerEdgeMcpMandatePactConsumerTest {

    private companion object {
        // Fixed values — must match DelegationProposalProviderFixture in delegation-service.
        const val PARTY_ID = "c0ffee00-2222-4333-8444-555566667777"
        const val GRANT_ID = "c0ffee00-6666-4777-8888-9999aaaabbbb"
        const val WITH_MANDATE = "an MCP grant allowed to make a payment proposal has a spending mandate"
        const val WITHOUT_MANDATE = "an MCP grant allowed to make a payment proposal exists for the customer"
        const val SHA = "[0-9a-f]{64}"
        const val ISO_INSTANT = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})"
        const val NEW_END = "2099-01-01T00:00:00Z"

        // Another customer: the grant is not theirs, so the store must answer as if it did not exist.
        const val STRANGER_ID = "c0ffee00-8888-4999-8aaa-bbbbccccdddd"
    }

    private lateinit var tokenServer: HttpServer

    @BeforeEach
    fun startTokenServer() {
        tokenServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val bytes = """{"access_token":"pact-token","expires_in":300}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    }

    @AfterEach
    fun stopTokenServer() {
        tokenServer.stop(0)
    }

    private fun resource(delegationBaseUrl: String, party: String = PARTY_ID): CustomerMcpMandateResource {
        val upstream = UpstreamClient().apply {
            tlsConfigurationName = java.util.Optional.empty()
            tokenEndpointBase = "http://127.0.0.1:${tokenServer.address.port}"
            clientId = "openbank-edge"
            clientSecret = "pact"
            tlsTrustCertificateFile = java.util.Optional.empty()
        }
        val mapper = ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        return CustomerMcpMandateResource(upstream, mockk { every { resolve(any()) } answers { firstArg() } }, mapper)
            .apply {
                jwt = mockk(relaxed = true) {
                    every { getClaim<String>("party_id") } returns party
                    every { subject } returns party
                    every { getClaim<Any?>("azp") } returns "openbank-app"
                    every { containsClaim("act") } returns false
                    every { audience } returns setOf("openbank-edge")
                }
                requestHeaders = mockk<HttpHeaders> { every { getHeaderString(any()) } returns null }
                delegationServiceUrl = delegationBaseUrl
                mcpConnectEnabled = true
            }
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun mandatePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(WITH_MANDATE)
        .uponReceiving("GET the spending mandate of an MCP grant")
        .path("/api/v1/delegations/mcp/grants/$GRANT_ID/spending-mandate")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to PARTY_ID))
        .willRespondWith()
        .status(200)
        .body(
            newJsonBody { o ->
                o.stringValue("grantId", GRANT_ID)
                o.stringValue("currency", "CZK")
                o.stringValue("payeePolicy", "KNOWN_PAYEES")
                o.numberType("revision", 0)
                o.stringMatcher("mandateSha256", SHA, "0".repeat(64))
            }.build(),
        )
        .given(WITH_MANDATE)
        .uponReceiving("PUT a narrower spending mandate for an MCP grant without SCA")
        .path("/api/v1/delegations/mcp/grants/$GRANT_ID/spending-mandate")
        .method("PUT")
        .headers(mapOf("Content-Type" to "application/json", "X-Customer-Party-Id" to PARTY_ID))
        .body(
            newJsonBody { o ->
                o.stringValue("currency", "CZK")
                o.numberValue("maxPerPayment", BigDecimal("1000.00"))
                o.numberValue("maxPerPeriod", BigDecimal("20000.00"))
                o.numberValue("periodDays", 7)
                o.stringValue("payeePolicy", "KNOWN_PAYEES")
            }.build(),
        )
        .willRespondWith()
        .status(200)
        .body(
            newJsonBody { o ->
                o.stringValue("grantId", GRANT_ID)
                o.stringValue("payeePolicy", "KNOWN_PAYEES")
                o.numberType("revision", 1)
                o.stringMatcher("mandateSha256", SHA, "0".repeat(64))
            }.build(),
        )
        .given(WITHOUT_MANDATE)
        .uponReceiving("PUT an earlier end for one MCP grant")
        .path("/api/v1/delegations/mcp/grants/$GRANT_ID/validity")
        .method("PUT")
        .headers(mapOf("Content-Type" to "application/json", "X-Customer-Party-Id" to PARTY_ID))
        .body(newJsonBody { o -> o.stringValue("validTo", NEW_END) }.build())
        .willRespondWith()
        .status(200)
        .body(
            newJsonBody { o ->
                o.stringValue("grantId", GRANT_ID)
                o.stringMatcher("validTo", ISO_INSTANT, NEW_END)
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "mandatePact")
    fun `the edge reads, narrows and shortens through the contracted routes`(mockServer: MockServer) {
        val edge = resource(mockServer.getUrl())
        val grant = UUID.fromString(GRANT_ID)
        assertThat(edge.getMandate(grant).status).isEqualTo(200)
        val narrower = CustomerMcpMandateResource.MandateRequest(
            currency = "CZK",
            maxPerPayment = BigDecimal("1000.00"),
            maxPerPeriod = BigDecimal("20000.00"),
            periodDays = 7,
            payeePolicy = "KNOWN_PAYEES",
        )
        assertThat(edge.putMandate(grant, narrower).status).isEqualTo(200)
        val end = CustomerMcpMandateResource.ValidityRequest(OffsetDateTime.parse(NEW_END))
        assertThat(edge.shortenValidity(grant, end).status).isEqualTo(200)
    }

    /** ADR-0279 #3 negative case: another customer's party never reads this grant's mandate. */
    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun strangerPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(WITH_MANDATE)
        .uponReceiving("GET the spending mandate of an MCP grant as a different customer")
        .path("/api/v1/delegations/mcp/grants/$GRANT_ID/spending-mandate")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to STRANGER_ID))
        .willRespondWith()
        .status(404)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "strangerPact")
    fun `another customer's party gets 404 and no mandate`(mockServer: MockServer) {
        val response = resource(mockServer.getUrl(), party = STRANGER_ID).getMandate(UUID.fromString(GRANT_ID))
        assertThat(response.status).isEqualTo(404)
    }
}
