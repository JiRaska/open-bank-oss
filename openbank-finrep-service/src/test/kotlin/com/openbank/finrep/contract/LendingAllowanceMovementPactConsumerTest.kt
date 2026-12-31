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
import com.openbank.finrep.infrastructure.client.LendingAllowanceMovementAdapter
import com.openbank.finrep.infrastructure.client.LendingAllowanceMovementRestClient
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
 * Consumer contract for lending's recorded allowance movements, read by F 12.01 and F 12.02 (#9889).
 * Lending replays the committed pact in `LendingLoanBookPactProviderVerificationTest`. The expected
 * path is a literal; the request path is reflected off [LendingAllowanceMovementRestClient].
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-lending-service", pactVersion = PactSpecVersion.V3)
class LendingAllowanceMovementPactConsumerTest {

    private val json = jacksonObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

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
    fun `an anonymous read is refused with 401`(server: MockServer) {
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
