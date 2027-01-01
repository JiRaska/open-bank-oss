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
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.infrastructure.client.AllowanceMovementResponse
import com.openbank.finrep.infrastructure.client.ExposureQualityResponse
import com.openbank.finrep.infrastructure.client.LendingAllowanceMovementAdapter
import com.openbank.finrep.infrastructure.client.LendingAllowanceMovementRestClient
import com.openbank.finrep.infrastructure.client.LendingExposureQualityAdapter
import com.openbank.finrep.infrastructure.client.LendingExposureQualityRestClient
import io.restassured.RestAssured.given
import io.restassured.response.Response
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
 * Consumer contract for lending's reporting reads: the recorded credit quality (F 18.00, F 19.00, #9888)
 * and the recorded allowance movements (F 12.01, F 12.02, #9889). Lending replays the committed pact in
 * `LendingLoanBookPactProviderVerificationTest`. The expected paths are literals; the request paths are
 * reflected off the REST clients.
 *
 * One class on purpose: each class overwrites the pact file of its consumer and provider, so a second
 * class for the same pair would drop these interactions.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-lending-service", pactVersion = PactSpecVersion.V3)
class LendingReportingPactConsumerTest {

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
    fun `an anonymous read of the credit quality is refused with 401`(server: MockServer) {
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

    @Pact(consumer = "openbank-finrep-service", provider = "openbank-lending-service")
    fun allowanceMovementsPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("one CZK loan moved from stage 1 to stage 2 in the first half of 2019")
        .uponReceiving("GET the recorded movements of the loss allowance for a FINREP period")
        .path("/api/v1/lending/reporting/allowance-movements")
        .query("from=2019-01-01&to=2019-06-30")
        .method("GET")
        .willRespondWith()
        .status(200)
        .body(
            newJsonBody { o ->
                o.stringValue("from", FROM)
                o.stringValue("to", TO)
                o.stringValue("cycleStatus", "COMPLETE")
                COUNTS.forEach { o.integerType(it, 0) }
                o.array("lines") { lines ->
                    lines.`object` { l ->
                        l.stringValue("currency", "CZK")
                        l.stringValue("stage", "STAGE_1")
                        l.numberType("opening", BigDecimal("50.00"))
                        l.numberType("origination", BigDecimal("0.00"))
                        l.numberType("firstAssessment", BigDecimal("0.00"))
                        l.numberType("creditRiskChange", BigDecimal("-50.00"))
                        l.numberType("derecognition", BigDecimal("0.00"))
                        l.numberType("writeOff", BigDecimal("0.00"))
                        l.numberType("closing", BigDecimal("0.00"))
                    }
                    lines.`object` { l ->
                        l.stringValue("currency", "CZK")
                        l.stringValue("stage", "STAGE_2")
                        l.numberType("opening", BigDecimal("0.00"))
                        l.numberType("origination", BigDecimal("0.00"))
                        l.numberType("firstAssessment", BigDecimal("0.00"))
                        l.numberType("creditRiskChange", BigDecimal("120.00"))
                        l.numberType("derecognition", BigDecimal("0.00"))
                        l.numberType("writeOff", BigDecimal("0.00"))
                        l.numberType("closing", BigDecimal("120.00"))
                    }
                }
                o.array("transfers") { transfers ->
                    transfers.`object` { t ->
                        t.stringValue("currency", "CZK")
                        t.stringValue("fromStage", "STAGE_1")
                        t.stringValue("toStage", "STAGE_2")
                        t.numberType("outstandingPrincipal", BigDecimal("1500.00"))
                    }
                }
            }.build(),
        )
        .toPact()

    /** The negative half (ADR-0279): lending must refuse the read when nobody is identified. */
    @Pact(consumer = "openbank-finrep-service", provider = "openbank-lending-service")
    fun anonymousMovementsRefusedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid identity is presented")
        .uponReceiving("GET the recorded movements of the loss allowance with no identity")
        .path("/api/v1/lending/reporting/allowance-movements")
        .query("from=2019-01-01&to=2019-06-30")
        .method("GET")
        .willRespondWith()
        .status(HTTP_UNAUTHORIZED)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "anonymousMovementsRefusedPact")
    fun `an anonymous read of the movements is refused with 401`(server: MockServer) {
        assertThat(ask(server).statusCode).isEqualTo(HTTP_UNAUTHORIZED)
    }

    @Test
    @PactTestFor(pactMethod = "allowanceMovementsPact")
    fun `the recorded movements bind into what the mappers read`(server: MockServer) {
        val answer = ask(server)
        assertThat(answer.statusCode).isEqualTo(HTTP_OK)
        val response = json.readValue<AllowanceMovementResponse>(answer.asString())
        val adapter = LendingAllowanceMovementAdapter(
            object : LendingAllowanceMovementRestClient {
                override fun allowanceMovements(from: String, to: String): Uni<AllowanceMovementResponse> =
                    Uni.createFrom().item(response)
            },
            enabled = true,
        )

        val movements = runBlocking {
            adapter.allowanceMovements(LocalDate.parse(FROM), LocalDate.parse(TO))
        }.result!!

        assertThat(movements.cycleStatus).isEqualTo("COMPLETE")
        assertThat(movements.lines.map { it.stage }).containsExactly(LoanStage.STAGE_1, LoanStage.STAGE_2)
        assertThat(movements.lines.last().closing).isEqualByComparingTo("120")
        assertThat(movements.transfers.single().outstandingPrincipal).isEqualByComparingTo("1500")
    }

    private fun ask(server: MockServer): Response {
        val client = LendingAllowanceMovementRestClient::class.java
        val (from, to) = client.declaredMethods.single().parameters
            .mapNotNull { it.getAnnotation(QueryParam::class.java)?.value }
        return given().baseUri(server.getUrl()).queryParam(from, FROM).queryParam(to, TO)
            .get(client.getAnnotation(Path::class.java).value)
    }

    private companion object {
        const val FROM = "2019-01-01"
        const val TO = "2019-06-30"
        const val HTTP_OK = 200
        const val HTTP_UNAUTHORIZED = 401
        val COUNTS = listOf(
            "unassessedLoans",
            "endedLoansWithoutRelease",
            "loansWithModelChange",
            "loansModified",
            "loansOnDemonstrationModel",
        )
    }
}
