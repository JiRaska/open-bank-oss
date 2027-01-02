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
import com.openbank.anacredit.infrastructure.client.CnbRateResponse
import com.openbank.anacredit.infrastructure.client.CnbRateRestClient
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/** The central-bank fixing that converts a commitment to EUR for the reporting threshold (#9890). */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-fx-service", pactVersion = PactSpecVersion.V3)
class CnbFixingPactConsumerTest {

    @Pact(consumer = "openbank-anacredit-service", provider = "openbank-fx-service")
    fun fixing(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an EUR/CZK CNB fixing is in effect on 2026-05-27")
        .uponReceiving("GET the EUR/CZK CNB fixing of a reference date")
        .path(PATH)
        .query("source=CNB&asOf=2026-05-27")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("baseCurrency", "EUR")
                o.stringValue("quoteCurrency", "CZK")
                o.decimalType("midRate", 24.90)
                o.stringMatcher(
                    "validFrom",
                    """\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z""",
                    "2026-05-26T22:00:00Z",
                )
            }.build(),
        )
        .toPact()

    /** No provider state: fx has no fixing from before the euro existed. */
    @Pact(consumer = "openbank-anacredit-service", provider = "openbank-fx-service")
    fun noFixing(builder: PactDslWithProvider): RequestResponsePact = builder
        .uponReceiving("GET the EUR/CZK CNB fixing of a day that has none")
        .path(PATH)
        .query("source=CNB&asOf=1998-12-31")
        .method("GET")
        .willRespondWith()
        .status(404)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "fixing")
    fun `the fixing binds with its rate and its day`(server: MockServer) {
        assertThat(clientPath(CnbRateRestClient::class, "rate")).isEqualTo("/api/v1/fx/rates/{base}/{quote}")
        val raw = given().baseUri(server.getUrl()).get("$PATH?source=CNB&asOf=2026-05-27")
            .then().statusCode(200).extract().asString()

        val rate = sourceMapper.readValue(raw, CnbRateResponse::class.java)
        assertThat(rate.midRate).isPositive()
        assertThat(rate.validFrom).isEqualTo("2026-05-26T22:00:00Z")
    }

    /** The adapter reads exactly this status as "no fixing"; any other failure stops the capture. */
    @Test
    @PactTestFor(pactMethod = "noFixing")
    fun `a day without a fixing is a 404`(server: MockServer) {
        given().baseUri(server.getUrl()).get("$PATH?source=CNB&asOf=1998-12-31").then().statusCode(404)
    }

    private companion object {
        const val PATH = "/api/v1/fx/rates/EUR/CZK"
    }
}
