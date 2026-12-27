// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.finrep.infrastructure.client.ExposureQualityResponse
import com.openbank.finrep.infrastructure.client.LendingExposureQualityAdapter
import com.openbank.finrep.infrastructure.client.LendingExposureQualityRestClient
import io.restassured.RestAssured.given
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Path
import jakarta.ws.rs.QueryParam
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Consumer contract for lending's recorded credit quality, read by F 18.00 and F 19.00 (#9888).
 * Lending replays the committed pact in `LendingLoanBookPactProviderVerificationTest`. The expected
 * path is a literal; the request path is reflected off [LendingExposureQualityRestClient].
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-lending-service", pactVersion = PactSpecVersion.V3)
class LendingExposureQualityPactConsumerTest {

    private val json = jacksonObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @Pact(consumer = "openbank-finrep-service", provider = "openbank-lending-service")
    fun exposureQualityPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("one forborne stage 3 CZK loan was assessed by a complete provisioning cycle on 2020-06-30")
        .uponReceiving("GET the recorded credit quality of the loan book on a FINREP report date")
        .path("/api/v1/lending/reporting/exposure-quality")
        .query("asOf=2020-06-30")
        .method("GET")
        .willRespondWith()
        .status(200)
        .body(
            newJsonBody { o ->
                o.stringValue("asOf", "2020-06-30")
                o.stringValue("cycleStatus", "COMPLETE")
                o.integerType("unassessedLoans", 0)
                o.integerType("loansWithForeignCurrencySecurity", 0)
                o.integerType("reschedulesWithoutMeasure", 0)
                o.array("lines") { lines ->
                    lines.`object` { l ->
                        l.stringValue("currency", "CZK")
                        l.stringValue("stage", "STAGE_3")
                        l.numberValue("daysPastDue", 120)
                        l.booleanValue("forborne", true)
                        l.booleanValue("nonPerformingBeforeForbearance", true)
                        l.booleanValue("nonPerformingSinceForbearance", true)
                        l.booleanValue("demonstrationModel", false)
                        l.numberType("outstandingPrincipal", BigDecimal("2009.95"))
                        l.numberType("expectedCreditLoss", BigDecimal("900.00"))
                        l.numberType("collateralReceived", BigDecimal("500.00"))
                        l.numberType("guaranteesReceived", BigDecimal("0.00"))
                    }
                }
            }.build(),
        )
        .toPact()

    /** The negative half (ADR-0279): lending must refuse the read when nobody is identified. */
    @Pact(consumer = "openbank-finrep-service", provider = "openbank-lending-service")
    fun anonymousReadRefusedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid identity is presented")
        .uponReceiving("GET the recorded credit quality with no identity")
        .path("/api/v1/lending/reporting/exposure-quality")
        .query("asOf=2020-06-30")
        .method("GET")
        .willRespondWith()
        .status(HTTP_UNAUTHORIZED)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "anonymousReadRefusedPact")
    fun `an anonymous read is refused with 401`(server: MockServer) {
        given().baseUri(server.getUrl()).queryParam("asOf", "2020-06-30")
            .get(LendingExposureQualityRestClient::class.java.getAnnotation(Path::class.java).value)
            .then().statusCode(HTTP_UNAUTHORIZED)
    }

    @Test
    @PactTestFor(pactMethod = "exposureQualityPact")
    fun `the recorded credit quality binds into what the mappers read`(server: MockServer) {
        val client = LendingExposureQualityRestClient::class.java
        val query = client.declaredMethods.single().parameters.first().getAnnotation(QueryParam::class.java).value
        val body = given().baseUri(server.getUrl()).queryParam(query, "2020-06-30")
            .get(client.getAnnotation(Path::class.java).value)
            .then().statusCode(200).extract().asString()
        val response = json.readValue<ExposureQualityResponse>(body)
        val adapter = LendingExposureQualityAdapter(
            object : LendingExposureQualityRestClient {
                override fun exposureQuality(asOf: String): Uni<ExposureQualityResponse> =
                    Uni.createFrom().item(response)
            },
            enabled = true,
        )

        val quality = runBlocking { adapter.exposureQualityAt(LocalDate.of(2020, 6, 30)) }.result!!

        assertThat(quality.cycleStatus).isEqualTo("COMPLETE")
        val line = quality.lines.single()
        assertThat(line.nonPerforming).isTrue()
        assertThat(line.forborne).isTrue()
        assertThat(line.outstandingPrincipal).isEqualByComparingTo("2009.95")
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
    }
}
