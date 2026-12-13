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
import com.openbank.customeredge.infrastructure.rest.CustomerProtectedAccountResource
import com.openbank.customeredge.infrastructure.rest.PartyMergeResolver
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.net.InetSocketAddress
import java.util.Optional
import java.util.UUID

/**
 * Consumer contract for the customer's protected-account status read (o.s.ř. §304c):
 * account-service `GET /api/v1/parties/{partyId}/protection`.
 *
 * The expected path is a LITERAL; the outgoing request comes from the real
 * [CustomerProtectedAccountResource] over the real [UpstreamClient]. Deriving both from one place
 * would be vacuous (#2290) — and here the failure is quiet: a wrong path answers 404 at the
 * provider, which the edge renders as "not protected", so a debtor would be told they have no
 * protected account while they do.
 *
 * Provider replay: account-service's `AccountPactFolderProviderVerificationTest` needs a `@State`
 * handler for the state below seeding an ESTABLISHED request for [PARTY_ID] on [ACCOUNT_ID].
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class CustomerEdgeProtectedAccountPactConsumerTest {

    private companion object {
        // Fixed UUIDs — must match the @State seed in account-service's provider verification.
        const val PARTY_ID = "66666666-7777-4888-8999-aaaaaaaaaaaa"
        const val ACCOUNT_ID = "77777777-8888-4999-8aaa-bbbbbbbbbbbb"
    }

    private lateinit var tokenServer: HttpServer

    @BeforeEach
    fun startTokenServer() {
        tokenServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/protocol/openid-connect/token") { exchange ->
                val body = """{"access_token":"pact-token","expires_in":300}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
    }

    @AfterEach
    fun stopTokenServer() {
        tokenServer.stop(0)
    }

    private fun resource(baseUrl: String): CustomerProtectedAccountResource {
        val upstream = UpstreamClient().apply {
            tlsConfigurationName = Optional.empty()
            tokenEndpointBase = "http://127.0.0.1:${tokenServer.address.port}"
            clientId = "openbank-edge"
            clientSecret = "pact"
            tlsTrustCertificateFile = Optional.empty()
        }
        return CustomerProtectedAccountResource(
            upstream,
            mockk<PartyMergeResolver> { every { resolve(any()) } answers { firstArg() } },
        ).apply {
            jwt = mockk {
                every { getClaim<String>("party_id") } returns PARTY_ID
                every { subject } returns PARTY_ID
            }
            objectMapper = ObjectMapper()
            accountServiceUrl = baseUrl
        }
    }

    @Pact(consumer = "openbank-customer-edge", provider = "openbank-account-service")
    fun protectionStatusPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a party with an ESTABLISHED protected account exists")
        .uponReceiving("GET the protected-account status of a party")
        // LITERAL, deliberately.
        .path("/api/v1/parties/$PARTY_ID/protection")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.booleanValue("protected", true)
                o.stringType("status", "ESTABLISHED")
                o.stringValue("designatedAccountId", ACCOUNT_ID)
                o.stringType("designatedAt", "2026-12-01")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "protectionStatusPact")
    fun `the edge's own request reads the token party's protected account`(mockServer: MockServer) {
        val response = resource(mockServer.getUrl()).forAccount(ACCOUNT_ID)

        // 404 here means the edge's request did not match the contract (or the projection lost
        // designatedAccountId) — which in production reads as "not protected".
        assertThat(response.status).isEqualTo(200)
        val body = ObjectMapper().readTree(response.entity as String)
        assertThat(body.path("protected").asBoolean()).isTrue()
        assertThat(body.path("designatedAccountId").asText()).isEqualTo(ACCOUNT_ID)
        assertThat(body.path("status").asText()).isEqualTo("ESTABLISHED")
    }
}
