// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.infrastructure.client.PartyTypeAdapter
import com.openbank.anacredit.infrastructure.client.PartyTypeResponse
import com.openbank.anacredit.infrastructure.client.PartyTypeRestClient
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/** The party type that decides whether a debtor is in AnaCredit's scope (#9890). */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-party-service", pactVersion = PactSpecVersion.V3)
class PartyTypePactConsumerTest {

    @Pact(consumer = "openbank-anacredit-service", provider = "openbank-party-service")
    fun company(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a party exists with both a legal name and a trading name")
        .uponReceiving("GET the party whose type puts a loan in AnaCredit's scope")
        .path("/api/v1/parties/$COMPANY")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { o -> o.stringValue("partyType", "COMPANY") }.build())
        .toPact()

    @Pact(consumer = "openbank-anacredit-service", provider = "openbank-party-service")
    fun unknown(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no party exists for the id")
        .uponReceiving("GET a debtor the party register does not hold")
        .path("/api/v1/parties/$UNKNOWN")
        .method("GET")
        .willRespondWith()
        .status(404)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "company")
    fun `a company is a legal entity`(server: MockServer) {
        assertThat(clientPath(PartyTypeRestClient::class, "getParty")).isEqualTo("/api/v1/parties/{id}")
        val raw = given().baseUri(server.getUrl()).get("/api/v1/parties/$COMPANY")
            .then().statusCode(200).extract().asString()

        val type = sourceMapper.readValue(raw, PartyTypeResponse::class.java).partyType
        assertThat(type?.let(PartyTypeAdapter::toCounterpartyType)).isEqualTo(CounterpartyType.LEGAL_ENTITY)
    }

    @Test
    @PactTestFor(pactMethod = "unknown")
    fun `an unknown debtor is a 404`(server: MockServer) {
        given().baseUri(server.getUrl()).get("/api/v1/parties/$UNKNOWN").then().statusCode(404)
    }

    private companion object {
        /** Seeded by party-service's provider state. */
        const val COMPANY = "b1b1b1b1-c2c2-4d4d-8e8e-f9f9f9f9f9f9"
        const val UNKNOWN = "00000000-0000-4000-8000-000000000001"
    }
}
