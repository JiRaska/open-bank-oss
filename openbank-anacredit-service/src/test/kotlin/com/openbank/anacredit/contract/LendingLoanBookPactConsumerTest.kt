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
import com.openbank.anacredit.infrastructure.client.LendingLoanBookAdapter
import com.openbank.anacredit.infrastructure.client.LendingLoanBookRestClient
import com.openbank.anacredit.infrastructure.client.LoanBookResponse
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.time.LocalDate
import java.util.UUID

/**
 * Lending's loan book as the AnaCredit capture reads it (#9890), replayed by
 * `LendingLoanBookPactProviderVerificationTest`. The stage is the one recorded for the date itself.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-lending-service", pactVersion = PactSpecVersion.V3)
class LendingLoanBookPactConsumerTest {

    @Pact(consumer = ANACREDIT, provider = "openbank-lending-service")
    fun assessedLoan(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the loan book holds one active CZK loan assessed in stage 3 on 2020-06-30")
        .uponReceiving("GET the loan book of a month end with that day's assessment")
        .path(PATH)
        .query("asOf=2020-06-30")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("asOf", "2020-06-30")
                o.minArrayLike("loans", 1, 1) { l ->
                    l.uuid("loanId", UUID.fromString("0190a4c0-0000-7000-8000-00000000000a"))
                    l.uuid("counterpartyRef", UUID.fromString("0190a4c0-0000-7000-8000-000000000001"))
                    l.stringType("currency", "CZK")
                    l.decimalType("outstandingPrincipal", 2009.95)
                    l.date("disbursedOn", "yyyy-MM-dd")
                    l.minArrayLike("remainingInstallments", 1, 1) { i ->
                        i.date("dueDate", "yyyy-MM-dd")
                        i.decimalType("principal", 995.00)
                        i.decimalType("interest", 10.05)
                    }
                    l.`object`("assessmentAtAsOf") { a -> a.stringValue("stage", "STAGE_3") }
                }
            }.build(),
        )
        .toPact()

    @Pact(consumer = ANACREDIT, provider = "openbank-lending-service")
    fun noIdentity(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid identity is presented")
        .uponReceiving("GET the loan book without a token")
        .path(PATH)
        .query("asOf=2020-06-30")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "assessedLoan")
    fun `the book binds to positions with the default status of that day`(server: MockServer) {
        assertThat(clientPath(LendingLoanBookRestClient::class, "loanBook")).isEqualTo(PATH)
        val raw = given().baseUri(server.getUrl()).queryParam("asOf", "2020-06-30").get(PATH)
            .then().statusCode(200).extract().asString()

        val date = LocalDate.parse("2020-06-30")
        val book = sourceMapper.readValue(raw, LoanBookResponse::class.java)
        assertThat(book.asOf).isEqualTo(date)
        assertThat(LendingLoanBookAdapter.toPosition(book.loans.single(), date).defaulted).isTrue()
    }

    @Test
    @PactTestFor(pactMethod = "noIdentity")
    fun `the book is refused without a token`(server: MockServer) {
        given().baseUri(server.getUrl()).queryParam("asOf", "2020-06-30").get(PATH).then().statusCode(401)
    }

    private companion object {
        /** A literal: only the provider replay can show that lending serves it (#2290). */
        const val PATH = "/api/v1/lending/loan-book"
    }
}
