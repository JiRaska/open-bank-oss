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
import com.openbank.party.infrastructure.client.PartyProtectionClient
import com.openbank.party.infrastructure.client.PartyProtectionRestClient
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.rest.client.RestClientBuilder
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import java.net.URI
import java.util.UUID

/**
 * Consumer contract: party-service -> account-service `GET /api/v1/parties/{partyId}/protection`, the
 * merge guard of #19284. Two provider facts decide whether a merge is allowed, so both are pinned: the
 * boolean `requestInProgress`, and the code that tells "nothing held for this party" from any other 404.
 *
 * Replayed by account-service's `AccountPactFolderProviderVerificationTest` (git pacts, on every PR)
 * under party-service's own machine identity; the 401 by `AccountNegativeAuthProviderVerificationTest`.
 */
@ExtendWith(PactConsumerTestExt::class)
@TestMethodOrder(MethodOrderer.MethodName::class)
@PactTestFor(providerName = PartyProtectionPactConsumerTest.PROVIDER, pactVersion = PactSpecVersion.V3)
class PartyProtectionPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun requestInProgressPact(builder: PactDslWithProvider): RequestResponsePact =
        status(builder, IN_PROGRESS_STATE, "GET merge-guard protection, request in progress", IN_PROGRESS_PARTY, true)

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun noRequestPact(builder: PactDslWithProvider): RequestResponsePact =
        status(builder, ACCOUNT_STATE, "GET merge-guard protection, no request", ACCOUNT_PARTY, false)

    private fun status(b: PactDslWithProvider, state: String, description: String, party: String, value: Boolean) = b
        .given(state)
        .uponReceiving(description)
        .path("/api/v1/parties/$party/protection")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.booleanValue("requestInProgress", value) }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unknownPartyPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(UNKNOWN_PARTY_STATE)
        .uponReceiving("GET merge-guard protection, party unknown to account-service")
        .path("/api/v1/parties/$UNKNOWN_PARTY/protection")
        .method("GET")
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { it.stringValue("code", "PROTECTION_PARTY_NOT_FOUND") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(PartyAccountListPactConsumerTest.NEGATIVE_AUTH_STATE)
        .uponReceiving("GET merge-guard protection with no M2M identity is refused")
        .path("/api/v1/parties/$IN_PROGRESS_PARTY/protection")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "requestInProgressPact")
    fun `a request in progress is reported`(mockServer: MockServer) {
        assertThat(inProgress(mockServer, IN_PROGRESS_PARTY)).isTrue()
    }

    @Test
    @PactTestFor(pactMethod = "noRequestPact")
    fun `a party with no request permits the merge`(mockServer: MockServer) {
        assertThat(inProgress(mockServer, ACCOUNT_PARTY)).isFalse()
    }

    @Test
    @PactTestFor(pactMethod = "unknownPartyPact")
    fun `a party account-service does not know permits the merge`(mockServer: MockServer) {
        assertThat(inProgress(mockServer, UNKNOWN_PARTY)).isFalse()
    }

    @Test
    @PactTestFor(pactMethod = "unauthenticatedPact")
    fun `a refused read propagates and never reads as no request`(mockServer: MockServer) {
        assertThatThrownBy { inProgress(mockServer, IN_PROGRESS_PARTY) }
            .isInstanceOfSatisfying(WebApplicationException::class.java) { assertThat(it.response.status).isEqualTo(401) }
    }

    /** The real adapter over the real generated REST client; only the token filter is not in play. */
    private fun inProgress(mockServer: MockServer, party: String): Boolean {
        val client = RestClientBuilder.newBuilder().baseUri(URI.create(mockServer.getUrl()))
            .build(PartyProtectionRestClient::class.java)
        return runBlocking {
            PartyProtectionClient(client, jacksonObjectMapper()).hasRequestInProgress(UUID.fromString(party))
        }
    }

    companion object {
        const val CONSUMER = "openbank-party-service"
        const val PROVIDER = "openbank-account-service"

        /** Seeded by account-service's PartyMergeProtectionReplay. */
        const val IN_PROGRESS_STATE = "a party with a protected-account request in progress exists"
        const val IN_PROGRESS_PARTY = "77777777-8888-4999-8aaa-dddddddddddd"

        const val ACCOUNT_STATE = "an account owned by a known party exists"
        const val ACCOUNT_PARTY = "66666666-7777-4888-8999-aaaaaaaaaaaa"

        const val UNKNOWN_PARTY_STATE = "no account and no protected-account request exist for the party"
        const val UNKNOWN_PARTY = "66666666-7777-4888-8999-aaaaaaaaaaab"
    }
}
