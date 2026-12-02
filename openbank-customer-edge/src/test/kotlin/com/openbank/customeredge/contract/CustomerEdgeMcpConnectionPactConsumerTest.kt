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
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectionActivityOutcome
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectionActivityPage
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnections
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.net.InetSocketAddress
import java.time.Clock
import java.util.Optional
import java.util.UUID

/**
 * Consumer-driven contract for customer-edge's reads of the customer's own MCP connections from
 * delegation-service (#16650): the connection list with `clientName` / `lastUsedAtEpochSecond`, one
 * connection's activity page, and the 404 for a connection that is not the customer's.
 *
 * The request side is produced by the REAL handlers (`listMcpConnections`,
 * `listMcpConnectionActivity`) through the REAL [UpstreamClient]; every expected path is a LITERAL
 * (#2290), so a route the edge builds wrongly reddens the provider replay, not just this test.
 *
 * Provider replay: delegation-service's `DelegationMcpConnectionPactFolderProviderVerificationTest`
 * (`@PactFolder`, every PR). The fixed ids and state names below are its `McpConnectionProviderFixture`.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-delegation-service", pactVersion = PactSpecVersion.V3)
class CustomerEdgeMcpConnectionPactConsumerTest {

    private companion object {
        // Fixed values — must match McpConnectionProviderFixture in delegation-service.
        const val PARTY = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"
        const val CONNECTION = "c0ffee00-aaaa-4bbb-8ccc-16650a000001"
        const val CLIENT = "mcp-hosted-reference"
        const val CLIENT_NAME = "Reference Assistant"
        const val LAST_USED_EPOCH_SECOND = 1_800_000_000L
        const val TOOL = "get_balance"
        const val CAPABILITY = "ACCOUNT_READ_BALANCES"

        const val WITH_ACTIVITY = "an MCP connection with activity exists for the customer"
        const val NOT_OWNED = "the MCP connection belongs to another customer"

        const val ISO_INSTANT = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})"
    }

    /** Loopback stand-in for the token endpoint the real [UpstreamClient] calls first. */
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

    private fun edgeResource(delegationBaseUrl: String): CustomerEdgeResource {
        val upstream = UpstreamClient().apply {
            tlsConfigurationName = Optional.empty()
            tokenEndpointBase = "http://127.0.0.1:${tokenServer.address.port}"
            clientId = "openbank-edge"
            clientSecret = "pact"
            tlsTrustCertificateFile = Optional.empty()
        }
        return CustomerEdgeResource(
            upstream,
            mockk(relaxed = true),
            inMemoryPaymentSessionStore(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            Clock.systemUTC(),
        ).apply {
            // The customer's own bank-app session: the only caller these routes admit.
            jwt = mockk(relaxed = true) {
                every { getClaim<String>("party_id") } returns PARTY
                every { subject } returns PARTY
                every { getClaim<Any?>("azp") } returns "openbank-app"
                every { containsClaim("act") } returns false
                every { audience } returns setOf("openbank-edge")
            }
            objectMapper = jacksonObjectMapper()
            partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
            delegationServiceUrl = delegationBaseUrl
            configureMcpConnect(true)
        }
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun listConnectionsPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(WITH_ACTIVITY)
        .uponReceiving("GET the customer's MCP connections with client name and last use")
        .path("/api/v1/delegations/mcp-connect/customer/connections")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to PARTY))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { root ->
                root.minArrayLike("connections", 1) { c ->
                    c.stringValue("connectionId", CONNECTION)
                    c.stringValue("partyId", PARTY)
                    c.stringValue("clientId", CLIENT)
                    c.stringType("resource", "https://mcp.test/customer/mcp")
                    c.integerType("expiresAtEpochSecond", 1_900_000_000L)
                    c.stringMatcher("status", "ACTIVE|REVOKED|EXPIRED", "ACTIVE")
                    c.minArrayLike("accounts", 1) { a ->
                        a.uuid("accountId")
                        a.array("capabilities") { it.stringValue(CAPABILITY) }
                    }
                    c.stringValue("clientName", CLIENT_NAME)
                    c.numberValue("lastUsedAtEpochSecond", LAST_USED_EPOCH_SECOND)
                }
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "listConnectionsPact")
    fun `the edge lists connections with client name and last use through the contracted route`(mockServer: MockServer) {
        val resp = edgeResource(mockServer.getUrl()).listMcpConnections()
        assertThat(resp.status).isEqualTo(200)
        val connection = (resp.entity as CustomerMcpConnections).connections.single()
        assertThat(connection.connectionId).isEqualTo(UUID.fromString(CONNECTION))
        assertThat(connection.clientName).isEqualTo(CLIENT_NAME)
        assertThat(connection.lastUsedAtEpochSecond).isEqualTo(LAST_USED_EPOCH_SECOND)
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun activityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(WITH_ACTIVITY)
        .uponReceiving("GET one page of an owned MCP connection's activity")
        .path("/api/v1/delegations/mcp-connect/customer/connections/$CONNECTION/activity")
        .query("limit=20")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to PARTY))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { root ->
                root.minArrayLike("entries", 1) { e ->
                    e.stringMatcher("occurredAt", ISO_INSTANT, "2027-01-15T08:00:00Z")
                    e.stringValue("tool", TOOL)
                    e.stringValue("capability", CAPABILITY)
                    e.stringValue("outcome", "ALLOWED")
                }
                root.nullValue("nextCursor")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "activityPact")
    fun `the edge reads a connection's activity through the contracted route`(mockServer: MockServer) {
        val resp = edgeResource(mockServer.getUrl()).listMcpConnectionActivity(UUID.fromString(CONNECTION), 20, null)
        assertThat(resp.status).isEqualTo(200)
        val entry = (resp.entity as CustomerMcpConnectionActivityPage).entries.single()
        assertThat(entry.tool).isEqualTo(TOOL)
        assertThat(entry.outcome).isEqualTo(CustomerMcpConnectionActivityOutcome.ALLOWED)
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun notOwnedActivityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NOT_OWNED)
        .uponReceiving("GET the activity of an MCP connection owned by another customer")
        .path("/api/v1/delegations/mcp-connect/customer/connections/$CONNECTION/activity")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to PARTY))
        .willRespondWith()
        .status(404)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "notOwnedActivityPact")
    fun `the edge answers 404 for another customer's connection`(mockServer: MockServer) {
        val resp = edgeResource(mockServer.getUrl()).listMcpConnectionActivity(UUID.fromString(CONNECTION), null, null)
        assertThat(resp.status).isEqualTo(404)
    }
}
