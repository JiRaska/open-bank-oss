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
import com.openbank.customeredge.domain.model.CustomerIdentity
import com.openbank.customeredge.infrastructure.rest.PayeeCheckRequest
import com.openbank.customeredge.infrastructure.rest.PayeeDecision
import com.openbank.customeredge.infrastructure.rest.PayeeOutcome
import com.openbank.customeredge.infrastructure.rest.PayeeResult
import com.openbank.customeredge.infrastructure.rest.PayeeVerification
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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
 * customer-edge -> vop-service `POST /api/v1/vop/verify` (#15759). The path is a LITERAL and the
 * request comes from the real [PayeeVerification] through the real [UpstreamClient] (#2290).
 *
 * The values pinned are the ones a drift would turn into a wrong message to the payer: each status,
 * the disclosed name, and the reason that separates "cannot be verified" from "did not work now".
 * Replayed by vop-service's `VopPactProviderVerificationTest` and, for the 401,
 * `VopNegativeAuthProviderVerificationTest`.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-vop-service", pactVersion = PactSpecVersion.V3)
class CustomerEdgeVopPactConsumerTest {

    private lateinit var tokenServer: HttpServer

    @BeforeEach
    fun startTokenServer() {
        tokenServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/protocol/openid-connect/token") { exchange ->
                val body = """{"access_token":"pact-token","expires_in":300}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
    }

    @AfterEach
    fun stopTokenServer() = tokenServer.stop(0)

    private fun verify(mockServer: MockServer, iban: String, name: String, confirmation: String?): PayeeResult {
        val upstream = UpstreamClient().apply {
            tlsConfigurationName = Optional.empty()
            tlsTrustCertificateFile = Optional.empty()
            tokenEndpointBase = "http://127.0.0.1:${tokenServer.address.port}"
            clientId = "openbank-edge"
            clientSecret = "pact"
        }
        val decision = PayeeVerification(
            upstream,
            mockk(relaxed = true),
            SimpleMeterRegistry(),
            mockServer.getUrl(),
            enforce = true,
            timeoutMs = 4000,
        ).decide(
            CustomerIdentity(UUID.randomUUID()),
            PayeeCheckRequest("payments.sepa", UUID.randomUUID().toString(), iban, name, "120.00", "EUR"),
            confirmation,
        )
        return (decision as PayeeDecision.Bound).result
    }

    private fun PactDslWithProvider.verification(
        description: String,
        iban: String,
        name: String,
        status: String,
        reason: String? = null,
        matchedName: String? = null,
    ): RequestResponsePact = given(HOLDER_STATE)
        .uponReceiving(description)
        .path("/api/v1/vop/verify")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("creditorIban", iban)
                o.stringValue("creditorName", name)
            }.build(),
        )
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("status", status)
                reason?.let { o.stringValue("reason", it) }
                matchedName?.let { o.stringValue("matchedName", it) }
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun matchPact(builder: PactDslWithProvider): RequestResponsePact =
        builder.verification("verify the exact holder name", KNOWN_IBAN, "Jirina Novackova", "match")

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun closeMatchPact(builder: PactDslWithProvider): RequestResponsePact = builder.verification(
        "verify a near miss of the holder name",
        KNOWN_IBAN,
        SWAPPED_NAME,
        "close_match",
        matchedName = HOLDER_NAME,
    )

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun noMatchPact(builder: PactDslWithProvider): RequestResponsePact =
        builder.verification("verify a different name", KNOWN_IBAN, "Petr Dvorak", "no_match")

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun foreignIbanPact(builder: PactDslWithProvider): RequestResponsePact = builder.verification(
        "verify a payee at a foreign bank",
        FOREIGN_IBAN,
        "Erika Mustermann",
        "no_data",
        reason = "no_scheme_connectivity",
    )

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("verify a payee with no caller identity is refused")
        .path("/api/v1/vop/verify")
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "matchPact")
    fun `a match is a match`(mockServer: MockServer) {
        assertThat(verify(mockServer, KNOWN_IBAN, "Jirina Novackova", null))
            .isEqualTo(PayeeResult(PayeeOutcome.MATCH))
    }

    @Test
    @PactTestFor(pactMethod = "closeMatchPact")
    fun `a close match carries the holder's name`(mockServer: MockServer) {
        assertThat(verify(mockServer, KNOWN_IBAN, SWAPPED_NAME, "close_match"))
            .isEqualTo(PayeeResult(PayeeOutcome.CLOSE_MATCH, HOLDER_NAME))
    }

    @Test
    @PactTestFor(pactMethod = "noMatchPact")
    fun `no match`(mockServer: MockServer) {
        assertThat(verify(mockServer, KNOWN_IBAN, "Petr Dvorak", "no_match"))
            .isEqualTo(PayeeResult(PayeeOutcome.NO_MATCH))
    }

    @Test
    @PactTestFor(pactMethod = "foreignIbanPact")
    fun `a foreign account is not verifiable, never a match`(mockServer: MockServer) {
        assertThat(verify(mockServer, FOREIGN_IBAN, "Erika Mustermann", "not_verifiable"))
            .isEqualTo(PayeeResult(PayeeOutcome.NOT_VERIFIABLE))
    }

    @Test
    @PactTestFor(pactMethod = "unauthenticatedPact")
    fun `a refused call is unavailable`(mockServer: MockServer) {
        assertThat(verify(mockServer, KNOWN_IBAN, "Jirina Novackova", "unavailable"))
            .isEqualTo(PayeeResult(PayeeOutcome.UNAVAILABLE))
    }

    private companion object {
        const val CONSUMER = "openbank-customer-edge"
        const val PROVIDER = "openbank-vop-service"

        /** Must match vop-service's `@State` handlers and its name-lookup stub. */
        const val HOLDER_STATE = "the bank holds a CZ account of Jiřina Nováčková"
        const val NEGATIVE_AUTH_STATE = "no valid M2M identity is presented"
        const val KNOWN_IBAN = "CZ6508000000192000145399"
        const val FOREIGN_IBAN = "DE89370400440532013000"
        const val HOLDER_NAME = "Jiřina Nováčková"
        const val SWAPPED_NAME = "Nováčková Jiřina"
    }
}
