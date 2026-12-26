// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.contract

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
import com.openbank.party.infrastructure.client.PartyCreditClient
import com.openbank.party.infrastructure.client.PartyCreditRestClient
import com.openbank.party.infrastructure.client.PartyOpenCreditBody
import io.restassured.RestAssured.given
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Path
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/**
 * Consumer contract: party-service -> lending-service `GET /api/v1/lending/parties/{partyId}/open-credit`,
 * a guard of the GDPR Art. 17 erasure (#15755). Replayed by lending's
 * `LendingLoanBookPactProviderVerificationTest` against its seeded loan book on every PR.
 */
@ExtendWith(PactConsumerTestExt::class)
@TestMethodOrder(MethodOrderer.MethodName::class)
@PactTestFor(providerName = PartyCreditPactConsumerTest.PROVIDER, pactVersion = PactSpecVersion.V3)
class PartyCreditPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun openCreditPact(builder: PactDslWithProvider): RequestResponsePact =
        answer(builder, "GET open credit of a party with an active loan", BORROWER, true)

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun noCreditPact(builder: PactDslWithProvider): RequestResponsePact =
        answer(builder, "GET open credit of a party lending does not know", STRANGER, false)

    private fun answer(b: PactDslWithProvider, description: String, party: String, open: Boolean) = b
        .given(LOAN_BOOK_STATE)
        .uponReceiving(description)
        .path("/api/v1/lending/parties/$party/open-credit")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.booleanValue("open", open) }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NO_IDENTITY_STATE)
        .uponReceiving("GET open credit with no M2M identity is refused")
        .path("/api/v1/lending/parties/$BORROWER/open-credit")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "openCreditPact")
    fun `an active loan is open credit`(mockServer: MockServer) {
        assertThat(openCredit(mockServer, BORROWER)).isTrue()
    }

    @Test
    @PactTestFor(pactMethod = "noCreditPact")
    fun `a party without credit may be erased`(mockServer: MockServer) {
        assertThat(openCredit(mockServer, STRANGER)).isFalse()
    }

    @Test
    @PactTestFor(pactMethod = "unauthenticatedPact")
    fun `a refused read never reads as no credit`(mockServer: MockServer) {
        assertThatThrownBy { openCredit(mockServer, BORROWER) }.isInstanceOf(WebApplicationException::class.java)
    }

    /** The path comes from the client's own `@Path`s and the pact's is a literal, so a moved route fails. */
    private fun openCredit(mockServer: MockServer, party: String): Boolean {
        val client = object : PartyCreditRestClient {
            override fun openCredit(partyId: UUID): Uni<PartyOpenCreditBody> = Uni.createFrom().item {
                val response = given().baseUri(mockServer.getUrl()).get(clientPath(partyId))
                if (response.statusCode !in 200..299) throw WebApplicationException(response.statusCode)
                jacksonObjectMapper().readValue<PartyOpenCreditBody>(response.asString())
            }
        }
        return runBlocking { PartyCreditClient(client).hasOpenCredit(UUID.fromString(party)) }
    }

    private fun clientPath(partyId: UUID): String {
        val type = PartyCreditRestClient::class.java
        val method = type.methods.single { it.name == "openCredit" }
        return (type.getAnnotation(Path::class.java).value + method.getAnnotation(Path::class.java).value)
            .replace("{partyId}", partyId.toString())
    }

    companion object {
        const val CONSUMER = "openbank-party-service"
        const val PROVIDER = "openbank-lending-service"

        // Lending's LoanBookPactState: one active loan of BORROWER.
        private const val LOAN_BOOK_STATE =
            "the loan book holds one active FIXED CZK loan with two remaining installments"
        private const val NO_IDENTITY_STATE = "no valid identity is presented"
        private const val BORROWER = "0190a4c0-0000-7000-8000-0000000c0001"
        private const val STRANGER = "0190a4c0-0000-7000-8000-0000000c00ff"
    }
}
