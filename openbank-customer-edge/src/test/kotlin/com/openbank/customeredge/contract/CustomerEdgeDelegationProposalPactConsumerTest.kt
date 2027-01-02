// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.LambdaDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.dsl.PactDslWithState
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.BusinessPaymentApprovals
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectionActivityPage
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnections
import com.openbank.customeredge.infrastructure.rest.CustomerMcpMandateResource
import com.openbank.customeredge.infrastructure.rest.CustomerMcpProposal
import com.openbank.customeredge.infrastructure.rest.DelegationSigningAdapter
import com.openbank.customeredge.infrastructure.rest.PaymentSessionStore
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Clock
import java.time.OffsetDateTime
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Consumer-driven contract for customer-edge's calls to delegation-service's payment-proposal store
 * (ADR-0383 D6): read one proposal, approve it (hash CAS), record its execution, and reject it.
 * Also the customer's own MCP connection reads (#16650): the list with client name and last use,
 * one connection's activity page, and the 404 for another customer's connection.
 *
 * Like every other edge contract, the request side is produced by the REAL production handler
 * (`getMcpProposal`, `approveMcpProposal`, `rejectMcpProposal`) through the REAL [UpstreamClient],
 * while every expected path below is a LITERAL (#2290). The edge builds these URLs by hand with no
 * `@Path` anywhere, so only this pact plus the provider replay can see a wrong route; a mocked
 * `UpstreamClient` (as in `McpProposalApprovalTest`) only proves the edge agrees with itself.
 *
 * `payloadSha256` is PINNED with `stringValue`, not type-matched: the edge recomputes the canonical
 * hash from the returned instruction and refuses on any difference, so the replay asserting the
 * provider's real hash for the seeded instruction equals the edge's is the cross-service check that
 * the two `canonicalSha256` implementations agree.
 *
 * Provider replay: delegation-service's `DelegationProposalPactFolderProviderVerificationTest`
 * (`@PactFolder`, runs on every PR). Its `@State` seeds and the fixed values below must stay in step.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-delegation-service", pactVersion = PactSpecVersion.V3)
class CustomerEdgeDelegationProposalPactConsumerTest {

    private companion object {
        // Fixed values — must match the @State seed in delegation-service's provider verification.
        const val PROPOSAL_ID = "c0ffee00-1111-4222-8333-444455556666"
        const val PARTY_ID = "c0ffee00-2222-4333-8444-555566667777"
        const val DEBTOR_ACCOUNT_ID = "c0ffee00-3333-4444-8555-666677778888"
        const val PAYMENT_ID = "c0ffee00-4444-4555-8666-777788889999"
        const val MCP_CLIENT = "mcp-hosted-reference"
        const val IBAN = "CZ6508000000192000145399"
        const val CREDITOR = "Elektrarna Praha a.s."
        const val AMOUNT = "1250.50"
        const val CURRENCY = "CZK"
        const val SCA_CHALLENGE = "c0ffee00-5555-4666-8777-88889999aaaa"

        const val PENDING = "a PENDING payment proposal exists for the customer"
        const val APPROVED = "an APPROVED payment proposal exists for the customer"

        val HASH: String = CustomerMcpProposal.canonicalSha256(
            UUID.fromString(PROPOSAL_ID),
            UUID.fromString(PARTY_ID),
            "DOMESTIC_PAYMENT",
            UUID.fromString(DEBTOR_ACCOUNT_ID),
            IBAN,
            CREDITOR,
            AMOUNT,
            CURRENCY,
            null,
        )

        // #16650 MCP connection reads — must match McpConnectionProviderFixture in delegation-service.
        const val MCP_PARTY = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"
        const val MCP_CONNECTION = "c0ffee00-aaaa-4bbb-8ccc-16650a000001"
        const val MCP_HOSTED_CLIENT = "mcp-hosted-reference"
        const val MCP_CLIENT_NAME = "Reference Assistant"
        const val MCP_LAST_USED = 1_800_000_000L
        const val MCP_TOOL = "get_balance"
        const val MCP_CAPABILITY = "ACCOUNT_READ_BALANCES"
        const val MCP_WITH_ACTIVITY = "an MCP connection with activity exists for the customer"
        const val MCP_NOT_OWNED = "the MCP connection belongs to another customer"
        const val ISO_INSTANT = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})"

        // ADR-0400 mandate routes (CustomerMcpMandateResource) — fixed values matching
        // DelegationProposalProviderFixture.seedMandateGrant in delegation-service.
        const val GRANT_ID = "c0ffee00-6666-4777-8888-9999aaaabbbb"
        const val WITH_MANDATE = "an MCP grant allowed to make a payment proposal has a spending mandate"
        const val WITHOUT_MANDATE = "an MCP grant allowed to make a payment proposal exists for the customer"
        const val SHA = "[0-9a-f]{64}"
        const val NEW_END = "2099-01-01T00:00:00Z"

        // Another customer: the grant is not theirs, so the store must answer as if it did not exist.
        const val STRANGER_ID = "c0ffee00-8888-4999-8aaa-bbbbccccdddd"
    }

    /**
     * Loopback stand-in for Keycloak's token endpoint AND for the services the approval path calls
     * besides delegation (account ownership, party name, the SCA consume, the domestic payment).
     * None of those are under contract here — each has its own pact — but the production approve
     * handler must reach the store calls for this contract to be exercised at all.
     */
    private lateinit var stubServer: HttpServer
    private val stubbedPaths = mutableListOf<String>()

    @BeforeEach
    fun startStubServer() {
        stubServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                synchronized(stubbedPaths) { stubbedPaths += "${exchange.requestMethod} $path" }
                val (status, body) = when {
                    path.endsWith("/protocol/openid-connect/token") ->
                        200 to """{"access_token":"pact-token","expires_in":300}"""
                    path.startsWith("/api/v1/accounts/") ->
                        200 to """{"id":"$DEBTOR_ACCOUNT_ID","partyId":"$PARTY_ID","accountNumber":"$IBAN"}"""
                    path.startsWith("/api/v1/parties/") ->
                        200 to """{"legalName":"Pact Customer"}"""
                    path.contains("/sca/challenges/") ->
                        200 to """{"status":"CONSUMED","purpose":"APPROVAL"}"""
                    path.endsWith("/domestic-payments") -> 201 to """{"id":"$PAYMENT_ID","status":"RECEIVED"}"""
                    else -> 404 to "{}"
                }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    }

    @AfterEach
    fun stopStubServer() {
        stubServer.stop(0)
    }

    private fun edgeResource(delegationBaseUrl: String): CustomerEdgeResource {
        val stub = "http://127.0.0.1:${stubServer.address.port}"
        val upstream = UpstreamClient().apply {
            tlsConfigurationName = java.util.Optional.empty()
            tokenEndpointBase = stub
            clientId = "openbank-edge"
            clientSecret = "pact"
            tlsTrustCertificateFile = java.util.Optional.empty()
        }
        return CustomerEdgeResource(
            upstream,
            mockk(relaxed = true),
            inMemoryPaymentSessionStore(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            Clock.systemUTC(),
        ).apply {
            // The customer's own bank-app session: the only caller the proposal routes admit.
            jwt = mockk(relaxed = true) {
                every { getClaim<String>("party_id") } returns PARTY_ID
                every { subject } returns PARTY_ID
                every { getClaim<Any?>("azp") } returns "openbank-app"
                every { containsClaim("act") } returns false
                every { audience } returns setOf("openbank-edge")
            }
            objectMapper = ObjectMapper()
            partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
            delegationServiceUrl = delegationBaseUrl
            accountServiceUrl = stub
            partyServiceUrl = stub
            scaServiceUrl = stub
            domesticPaymentServiceUrl = stub
            sepaPaymentServiceUrl = stub
        }
    }

    private fun LambdaDslJsonBody.proposal(status: String) {
        stringValue("id", PROPOSAL_ID)
        stringValue("partyId", PARTY_ID)
        stringValue("status", status)
        stringValue("mcpClientId", MCP_CLIENT)
        stringValue("operationType", "DOMESTIC_PAYMENT")
        stringValue("debtorAccountId", DEBTOR_ACCOUNT_ID)
        stringValue("creditorIban", IBAN)
        stringValue("creditorName", CREDITOR)
        stringValue("amount", AMOUNT)
        stringValue("currency", CURRENCY)
        stringValue("payloadSha256", HASH)
        stringValue("approvalRequestId", "mcp-proposal:$PROPOSAL_ID")
        stringMatcher("expiresAt", ISO_INSTANT, "2099-01-01T00:00:00Z")
    }

    private fun PactDslWithState.readPending() = this
        .uponReceiving("GET one payment proposal scoped to its customer")
        .path("/api/v1/payment-proposals/native/$PROPOSAL_ID")
        .query("partyId=$PARTY_ID")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to PARTY_ID))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.proposal("PENDING") }.build())

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun readProposalPact(builder: PactDslWithProvider): RequestResponsePact =
        builder.given(PENDING).readPending().toPact()

    @Test
    @PactTestFor(pactMethod = "readProposalPact")
    fun `the edge reads one proposal through the party-scoped route`(mockServer: MockServer) {
        val resp = edgeResource(mockServer.getUrl()).getMcpProposal(UUID.fromString(PROPOSAL_ID))
        assertThat(resp.status).isEqualTo(200)
        val parsed = CustomerMcpProposal.parse(ObjectMapper(), resp.entity as String)
        assertThat(parsed).describedAs("the contracted body must parse as a proposal").isNotNull()
        assertThat(parsed!!.canonicalSha256()).isEqualTo(HASH)
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun approveProposalPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(PENDING).readPending()
        .given(PENDING)
        .uponReceiving("POST approve a payment proposal with its payload hash")
        .path("/api/v1/payment-proposals/native/$PROPOSAL_ID/approve")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "X-Customer-Party-Id" to PARTY_ID))
        .matchHeader("Idempotency-Key", ".+", "mcp-proposal-approve-$PROPOSAL_ID-$SCA_CHALLENGE")
        .body(
            newJsonBody { o ->
                o.stringValue("partyId", PARTY_ID)
                o.stringValue("payloadSha256", HASH)
            }.build(),
        )
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.proposal("APPROVED") }.build())
        .given(APPROVED)
        .uponReceiving("POST record the execution of an approved payment proposal")
        .path("/api/v1/payment-proposals/native/$PROPOSAL_ID/execution")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "X-Customer-Party-Id" to PARTY_ID))
        .matchHeader("Idempotency-Key", ".+", "mcp-proposal-execution-$PROPOSAL_ID-$PAYMENT_ID")
        .body(
            newJsonBody { o ->
                o.stringValue("partyId", PARTY_ID)
                o.stringValue("payloadSha256", HASH)
                o.stringValue("paymentId", PAYMENT_ID)
            }.build(),
        )
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.proposal("EXECUTED")
                o.stringValue("executedPaymentId", PAYMENT_ID)
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "approveProposalPact")
    fun `the edge approves then records execution through the contracted routes`(mockServer: MockServer) {
        val resp = edgeResource(mockServer.getUrl())
            .approveMcpProposal(UUID.fromString(PROPOSAL_ID), """{"payloadSha256":"$HASH"}""", SCA_CHALLENGE)
        assertThat(resp.status).describedAs("stub calls: $stubbedPaths").isEqualTo(201)
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun rejectProposalPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(PENDING)
        .uponReceiving("POST reject a payment proposal")
        .path("/api/v1/payment-proposals/native/$PROPOSAL_ID/reject")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "X-Customer-Party-Id" to PARTY_ID))
        .matchHeader("Idempotency-Key", ".+", "mcp-proposal-reject-$PROPOSAL_ID")
        .body(newJsonBody { o -> o.stringValue("partyId", PARTY_ID) }.build())
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.proposal("REJECTED") }.build())
        .toPact()

    @Test
    @PactTestFor(pactMethod = "rejectProposalPact")
    fun `the edge rejects through the contracted route`(mockServer: MockServer) {
        val resp = edgeResource(mockServer.getUrl()).rejectMcpProposal(UUID.fromString(PROPOSAL_ID))
        assertThat(resp.status).isEqualTo(200)
    }

    /**
     * #16650: the connection-read routes, as the MCP connection's owner ([MCP_PARTY]) in their own
     * app session, through the same real [UpstreamClient]. Provider replay:
     * `DelegationMcpConnectionPactFolderProviderVerificationTest` (states named "MCP connection").
     * One class writes this pact file because `pact.writer.overwrite` is on: a second consumer
     * class for the same pair would replace these interactions, not join them.
     */
    private fun mcpConnectionEdge(delegationBaseUrl: String): CustomerEdgeResource =
        edgeResource(delegationBaseUrl).apply {
            jwt = mockk(relaxed = true) {
                every { getClaim<String>("party_id") } returns MCP_PARTY
                every { subject } returns MCP_PARTY
                every { getClaim<Any?>("azp") } returns "openbank-app"
                every { containsClaim("act") } returns false
                every { audience } returns setOf("openbank-edge")
            }
            objectMapper = jacksonObjectMapper()
            configureMcpConnect(true)
        }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun listConnectionsPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(MCP_WITH_ACTIVITY)
        .uponReceiving("GET the customer's MCP connections with client name and last use")
        .path("/api/v1/delegations/mcp-connect/customer/connections")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to MCP_PARTY))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { root ->
                root.minArrayLike("connections", 1) { c ->
                    c.stringValue("connectionId", MCP_CONNECTION)
                    c.stringValue("partyId", MCP_PARTY)
                    c.stringValue("clientId", MCP_HOSTED_CLIENT)
                    c.stringType("resource", "https://mcp.test/customer/mcp")
                    c.integerType("expiresAtEpochSecond", 1_900_000_000)
                    c.stringMatcher("status", "ACTIVE|REVOKED|EXPIRED", "ACTIVE")
                    c.minArrayLike("accounts", 1) { a ->
                        a.uuid("accountId")
                        a.array("capabilities") { it.stringValue(MCP_CAPABILITY) }
                    }
                    c.stringValue("clientName", MCP_CLIENT_NAME)
                    c.numberValue("lastUsedAtEpochSecond", MCP_LAST_USED)
                }
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "listConnectionsPact")
    fun `the edge lists connections with client name and last use`(mockServer: MockServer) {
        val resp = mcpConnectionEdge(mockServer.getUrl()).listMcpConnections()
        assertThat(resp.status).isEqualTo(200)
        val connection = (resp.entity as CustomerMcpConnections).connections.single()
        assertThat(connection.connectionId).isEqualTo(UUID.fromString(MCP_CONNECTION))
        assertThat(connection.clientName).isEqualTo(MCP_CLIENT_NAME)
        assertThat(connection.lastUsedAtEpochSecond).isEqualTo(MCP_LAST_USED)
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun activityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(MCP_WITH_ACTIVITY)
        .uponReceiving("GET one page of an owned MCP connection's activity")
        .path("/api/v1/delegations/mcp-connect/customer/connections/$MCP_CONNECTION/activity")
        .query("limit=20")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to MCP_PARTY))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { root ->
                root.minArrayLike("entries", 1) { e ->
                    e.stringMatcher("occurredAt", ISO_INSTANT, "2027-01-15T08:00:00Z")
                    e.stringValue("tool", MCP_TOOL)
                    e.stringValue("capability", MCP_CAPABILITY)
                    e.stringValue("outcome", "ALLOWED")
                }
                root.nullValue("nextCursor")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "activityPact")
    fun `the edge reads a connection's activity through the contracted route`(mockServer: MockServer) {
        val resp = mcpConnectionEdge(mockServer.getUrl())
            .listMcpConnectionActivity(UUID.fromString(MCP_CONNECTION), "20", null)
        assertThat(resp.status).isEqualTo(200)
        val entry = (resp.entity as CustomerMcpConnectionActivityPage).entries.single()
        assertThat(entry.tool).isEqualTo(MCP_TOOL)
        assertThat(entry.outcome).isEqualTo("ALLOWED")
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun notOwnedActivityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(MCP_NOT_OWNED)
        .uponReceiving("GET the activity of an MCP connection owned by another customer")
        .path("/api/v1/delegations/mcp-connect/customer/connections/$MCP_CONNECTION/activity")
        .method("GET")
        .headers(mapOf("X-Customer-Party-Id" to MCP_PARTY))
        .willRespondWith()
        .status(404)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "notOwnedActivityPact")
    fun `the edge answers 404 for another customer's connection`(mockServer: MockServer) {
        val resp = mcpConnectionEdge(mockServer.getUrl())
            .listMcpConnectionActivity(UUID.fromString(MCP_CONNECTION), null, null)
        assertThat(resp.status).isEqualTo(404)
    }

    // --- ADR-0400: spending mandate and per-account validity routes ---

    private fun mandateResource(delegationBaseUrl: String, party: String = PARTY_ID): CustomerMcpMandateResource {
        val upstream = UpstreamClient().apply {
            tlsConfigurationName = java.util.Optional.empty()
            tokenEndpointBase = "http://127.0.0.1:${stubServer.address.port}"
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
        val edge = mandateResource(mockServer.getUrl())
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
        val response = mandateResource(mockServer.getUrl(), party = STRANGER_ID).getMandate(UUID.fromString(GRANT_ID))
        assertThat(response.status).isEqualTo(404)
    }

    // #15759: a company payment to a payee known only by a payment session, held for co-signature.
    // Provider replay: DelegationHeldPaymentPactFolderProviderVerificationTest.
    private fun PactDslWithState.heldPaymentCall(description: String, path: String) = this
        .uponReceiving(description)
        .path("/api/v1/entities/${HeldPayment.COMPANY}/$path")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "X-Customer-Party-Id" to HeldPayment.COMPANY))

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-delegation-service")
    fun holdSessionPaymentPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(HeldPayment.TWO_SIGNATURES)
        .heldPaymentCall("POST bind a held payment to its submission key", "approval-requests/submissions/claim")
        .body(
            newJsonBody { o ->
                o.stringValue("initiatorPartyId", HeldPayment.INITIATOR)
                o.booleanValue("enforceApprovalPolicy", true)
                o.heldSubmission()
            }.build(),
        )
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.stringValue("mode", "HELD") }.build())
        .given(HeldPayment.TWO_SIGNATURES)
        .heldPaymentCall("POST evaluate the signatures a held payment needs", "signing/evaluate")
        .body(
            newJsonBody { o ->
                o.stringValue("kind", "PAYMENT")
                o.stringValue("amount", HeldPayment.AMOUNT)
                o.stringValue("currency", "CZK")
                o.stringValue("creditorIban", HeldPayment.CREDITOR_IBAN)
                o.stringValue("rail", "DOMESTIC")
            }.build(),
        )
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.numberValue("required", 2) }.build())
        .given(HeldPayment.CLAIMED_AND_SIGNED)
        .heldPaymentCall("POST hold a payment whose payee came from a payment session", "approval-requests")
        .body(
            newJsonBody { o ->
                o.stringValue("kind", "PAYMENT")
                o.heldSubmission()
                o.`object`("initiatorSignature") { signature ->
                    signature.stringValue("partyId", HeldPayment.INITIATOR)
                    signature.stringValue("scaChallengeId", HeldPayment.CHALLENGE)
                }
                o.booleanValue("creditorFromPaymentSession", true)
            }.build(),
        )
        .willRespondWith()
        .status(201)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("id")
                o.stringValue("status", "PENDING")
                o.numberValue("required", 2)
                o.numberValue("collected", 1)
                o.stringMatcher("payloadSha256", SHA, "d".repeat(64))
                o.stringMatcher("expiresAt", ISO_INSTANT, "2099-01-01T00:00:00Z")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "holdSessionPaymentPact")
    fun `the edge holds a company payment to a payee from a payment session`(mockServer: MockServer) {
        HeldPaymentEdge(mockServer.getUrl()).use { edge ->
            val held = edge.pay()
            assertThat(held.status).describedAs("answer: ${held.entity}").isEqualTo(202)

            // The customer signed the mask that the session showed them, not the resolved account.
            val signed = ObjectMapper().readTree(edge.consumed.single())
            assertThat(signed.path("creditor").asText()).isEqualTo(HeldPayment.MASK)
            assertThat(signed.path("amount").asText()).isEqualTo(HeldPayment.AMOUNT)
            assertThat(signed.path("currency").asText()).isEqualTo("CZK")
        }
    }
}

/**
 * One held payment, the same in every contract it passes through. INITIATOR, CHALLENGE, MASK and AMOUNT
 * are what sca-service reports in DelegationScaChallengePactConsumerTest (delegation-service).
 */
private object HeldPayment {
    const val INITIATOR = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    const val CHALLENGE = "c1575900-0000-4000-8000-000000000002"
    const val COMPANY = "c1575900-1111-4000-8000-000000000001"
    const val DEBTOR_ACCOUNT = "c1575900-2222-4000-8000-000000000001"
    const val PAYEE_ACCOUNT = "c1575900-3333-4000-8000-000000000001"
    const val PAYEE_PARTY = "c1575900-4444-4000-8000-000000000001"
    const val CREDITOR_IBAN = "CZ6508000000192000145399"
    const val MASK = "CZ\u20265399"
    const val AMOUNT = "120000.00"
    const val IDEMPOTENCY_KEY = "held-payment-contract"

    // Digests that customer-edge derives from the synthetic values above.
    const val CORRELATION = "91f7e5c17807827a96b15ecb8112c6a9739e23c7f469667ebe724788f7749916"
    const val SCOPE = "09aec354d13b0b18fbae3722d2b98de4547192c563e6b5823ef469b55003fa7a"

    const val TWO_SIGNATURES = "a company needs two signatures for a held payment"
    const val CLAIMED_AND_SIGNED = "a held payment is bound to its submission and signed by its initiator"
}

private fun LambdaDslJsonBody.heldSubmission() {
    stringMatcher("submissionKeyDigest", "[0-9a-f]{64}", "a".repeat(64))
    stringValue("submissionCorrelation", HeldPayment.CORRELATION)
    `object`("payload") { payload ->
        payload.stringValue("rail", "DOMESTIC")
        payload.stringValue("amount", HeldPayment.AMOUNT)
        payload.stringValue("currency", "CZK")
        payload.stringValue("creditorIban", HeldPayment.CREDITOR_IBAN)
        payload.stringValue("creditorName", "Dodavatel s.r.o.")
        payload.stringValue("debtorAccountId", HeldPayment.DEBTOR_ACCOUNT)
        payload.`object`("railRequest") { rail ->
            rail.stringValue("debtorAccountId", HeldPayment.DEBTOR_ACCOUNT)
            rail.stringValue("debtorAccountNumber", "123456789")
            rail.stringValue("debtorBankCode", "0100")
            rail.stringValue("debtorName", "Firma s.r.o.")
            rail.stringValue("creditorAccountNumber", "19-2000145399")
            rail.stringValue("creditorBankCode", "0800")
            rail.stringValue("customerSubmissionScope", HeldPayment.SCOPE)
            rail.stringValue("creditorName", "Dodavatel s.r.o.")
            rail.numberValue("amount", BigDecimal(HeldPayment.AMOUNT))
            rail.stringValue("currency", "CZK")
            rail.stringValue("priority", "STANDARD")
        }
    }
}

/** The real payment handler acting for a company; everything except delegation-service is a loopback stub. */
private class HeldPaymentEdge(delegationBaseUrl: String) : AutoCloseable {
    val consumed = CopyOnWriteArrayList<String>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val request = exchange.requestBody.use { it.readBytes().decodeToString() }
            if (path == "/api/v1/sca/challenges/${HeldPayment.CHALLENGE}/consume") consumed += request
            val body = answer(path)
            val bytes = (body ?: "{}").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val stub = "http://127.0.0.1:${server.address.port}"
    private val sessions = inMemoryPaymentSessionStore()
    private val upstream = UpstreamClient().apply {
        tlsConfigurationName = Optional.empty()
        tokenEndpointBase = stub
        clientId = "openbank-edge"
        clientSecret = "pact"
        tlsTrustCertificateFile = Optional.empty()
    }
    private val resource = CustomerEdgeResource(
        upstream,
        mockk(relaxed = true),
        sessions,
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ).apply {
        jwt = mockk(relaxed = true) {
            every { getClaim<String>("party_id") } returns HeldPayment.INITIATOR
            every { subject } returns HeldPayment.INITIATOR
        }
        requestHeaders = mockk { every { getHeaderString("X-Acting-For") } returns HeldPayment.COMPANY }
        actingForResolver = ActingForResolver(upstream, ObjectMapper(), Clock.systemUTC(), stub, true)
        partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
        objectMapper = ObjectMapper()
        accountServiceUrl = stub
        partyServiceUrl = stub
        scaServiceUrl = stub
        domesticPaymentServiceUrl = stub
        val signing = DelegationSigningAdapter(upstream, ObjectMapper()).apply {
            delegationServiceUrl = delegationBaseUrl
        }
        businessApprovals =
            BusinessPaymentApprovals(signing, upstream, ObjectMapper(), mockk(relaxed = true), enforce = true)
    }

    fun pay(): Response {
        val token = sessions.create(
            HeldPayment.PAYEE_ACCOUNT,
            HeldPayment.PAYEE_PARTY,
            "Dodavatel s.r.o.",
            null,
            PaymentSessionStore.maskIban(HeldPayment.CREDITOR_IBAN),
        )
        val body = """{"debtorAccountId":"${HeldPayment.DEBTOR_ACCOUNT}","amount":"${HeldPayment.AMOUNT}",""" +
            """"paymentSessionToken":"$token","creditorName":"Dodavatel s.r.o."}"""
        return resource.createDomesticPayment(body, HeldPayment.IDEMPOTENCY_KEY, HeldPayment.CHALLENGE)
    }

    private fun answer(path: String): String? = when (path) {
        "/api/v1/parties/${HeldPayment.INITIATOR}/acting-for" ->
            """[{"partyId":"${HeldPayment.COMPANY}","partyType":"COMPANY","status":"ACTIVE"}]"""
        "/api/v1/parties/${HeldPayment.COMPANY}" -> """{"legalName":"Firma s.r.o."}"""
        "/api/v1/accounts/${HeldPayment.DEBTOR_ACCOUNT}" ->
            """{"partyId":"${HeldPayment.COMPANY}","accountNumber":"CZ1801000000000123456789"}"""
        "/api/v1/accounts/${HeldPayment.PAYEE_ACCOUNT}" ->
            """{"partyId":"${HeldPayment.PAYEE_PARTY}","accountNumber":"${HeldPayment.CREDITOR_IBAN}"}"""
        "/api/v1/sca/challenges/${HeldPayment.CHALLENGE}/consume" -> """{"status":"COMPLETED"}"""
        else -> """{"access_token":"pact-token","expires_in":300}""".takeIf { path.endsWith("/openid-connect/token") }
    }

    override fun close() = server.stop(0)
}
