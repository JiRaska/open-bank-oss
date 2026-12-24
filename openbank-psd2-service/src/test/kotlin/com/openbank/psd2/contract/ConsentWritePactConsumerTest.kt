// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.psd2.infrastructure.client.ConsentServiceRestClient
import com.openbank.psd2.infrastructure.client.CreateConsentRestRequest
import com.openbank.psd2.infrastructure.client.RevokeConsentRestRequest
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.time.OffsetDateTime

/**
 * Consumer contract for the consent changes psd2-service makes (#15016): create, activate, reject, revoke.
 *
 * A new consent must be `PENDING_SCA`; psd2 treats anything else as an outage. A successful activation is
 * not pinned here: consent-service checks the challenge with sca-service, which the replay does not run.
 * The unknown consent pins the route and its query parameter instead.
 *
 * Expected paths are LITERALS; only the outgoing ones are read off the client's `@Path` (#2290).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-consent-service", pactVersion = PactSpecVersion.V3)
class ConsentWritePactConsumerTest {

    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    private val createBody: String = mapper.writeValueAsString(
        CreateConsentRestRequest(
            partyId = PARTY_ID,
            granteeId = GRANTEE_ID,
            granteeType = "TPP",
            granteeName = "Synthetic Pay",
            scopes = setOf("ACCOUNTS_READ"),
            accountIbans = listOf("CZ6508000000192000145399"),
            // consent-service shortens it to its own maximum.
            validTo = OffsetDateTime.parse("2099-01-01T00:00:00Z"),
            redirectUri = null,
            tppTransactionId = "a5016003-0000-4000-8000-000000000001",
        ),
    )
    private val revokeBody: String = mapper.writeValueAsString(RevokeConsentRestRequest("Deleted by the third party"))

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun createPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("psd2-service may record a third-party consent")
        .uponReceiving("POST a consent a third party asks for")
        .path(EXPECTED_PATH)
        .method("POST")
        .headers(JSON)
        .body(createBody)
        .willRespondWith()
        .status(201)
        .headers(JSON)
        .body(
            newJsonBody { o ->
                o.stringMatcher("id", UUID_SHAPE, PENDING_ID)
                o.stringValue("status", "PENDING_SCA")
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun activateUnknownPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no consent exists with the pact unknown-consent id")
        .uponReceiving("POST activate a consent id nobody holds")
        .path("$EXPECTED_PATH/$UNKNOWN_ID/activate")
        .query("scaSessionId=$CHALLENGE_ID")
        .method("POST")
        .willRespondWith()
        .status(404)
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun rejectPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a PENDING_SCA third-party consent exists")
        .uponReceiving("POST reject a consent the PSU refused")
        .path("$EXPECTED_PATH/$PENDING_ID/reject")
        .query("reason=Refused")
        .method("POST")
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(newJsonBody { it.stringValue("status", "REJECTED") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun revokePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an ACTIVE third-party consent exists")
        .uponReceiving("DELETE a consent on behalf of its grantee")
        .path("$EXPECTED_PATH/$ACTIVE_ID")
        .query("partyId=$PARTY_ID&granteeId=$GRANTEE_ID")
        .method("DELETE")
        .headers(JSON)
        .body(revokeBody)
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(newJsonBody { it.stringValue("status", "REVOKED") }.build())
        .toPact()

    @Test
    @PactTestFor(pactMethod = "createPact")
    fun `a new consent waits for the PSU`(server: MockServer) {
        val status = given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(createBody)
            .post(BASE).then().statusCode(201).extract().path<String>("status")
        assertThat(status).isEqualTo("PENDING_SCA")
    }

    @Test
    @PactTestFor(pactMethod = "activateUnknownPact")
    fun `an unknown consent cannot be activated`(server: MockServer) {
        given().baseUri(server.getUrl()).queryParam("scaSessionId", CHALLENGE_ID)
            .post(clientPath("activate", UNKNOWN_ID)).then().statusCode(404)
    }

    @Test
    @PactTestFor(pactMethod = "rejectPact")
    fun `a refused consent is rejected`(server: MockServer) {
        given().baseUri(server.getUrl()).queryParam("reason", "Refused")
            .post(clientPath("reject", PENDING_ID)).then().statusCode(200)
    }

    @Test
    @PactTestFor(pactMethod = "revokePact")
    fun `a deleted consent is revoked`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType(JSON_TYPE).body(revokeBody)
            .queryParam("partyId", PARTY_ID).queryParam("granteeId", GRANTEE_ID)
            .delete(clientPath("revoke", ACTIVE_ID)).then().statusCode(200)
    }

    private companion object {
        const val CONSUMER = "openbank-psd2-service"
        const val PROVIDER = "openbank-consent-service"
        const val JSON_TYPE = "application/json"
        val JSON = mapOf("Content-Type" to JSON_TYPE)
        const val UUID_SHAPE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

        /** Seeded by consent-service's `ThirdPartyConsentPactFixture` under these exact ids. */
        const val PENDING_ID = "a5016001-0000-4000-8000-000000000001"
        const val ACTIVE_ID = "a5016001-0000-4000-8000-000000000002"
        const val PARTY_ID = "a5016002-0000-4000-8000-000000000001"
        const val GRANTEE_ID = "PSDCZ-CNB-00000001"
        const val UNKNOWN_ID = "00000000-0000-4000-8000-0000000c0de0"
        const val CHALLENGE_ID = "b5016001-0000-4000-8000-000000000001"

        const val EXPECTED_PATH = "/api/v1/consents"

        private val BASE: String = ConsentServiceRestClient::class.java.getAnnotation(Path::class.java).value
        private fun clientPath(method: String, id: String): String = BASE +
            ConsentServiceRestClient::class.java.methods.single { it.name == method }
                .getAnnotation(Path::class.java).value.replace("{id}", id)
    }
}
