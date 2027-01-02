// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactBuilder
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.consumer.junit5.ProviderType
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Interaction
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.anacredit.application.port.out.LoanStageProjectionRepository
import com.openbank.anacredit.domain.model.LoanStageProjection
import com.openbank.anacredit.infrastructure.client.LendingLoanBookAdapter
import com.openbank.anacredit.infrastructure.client.LendingLoanBookRestClient
import com.openbank.anacredit.infrastructure.client.LoanBookResponse
import com.openbank.anacredit.infrastructure.kafka.LoanStageEventConsumer
import com.openbank.anacredit.infrastructure.observability.AnaCreditMetricsAdapter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.restassured.RestAssured.given
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Everything anacredit-service exchanges with lending under contract: the loan book it reads (#9890) and the
 * `loan.stage_changed` event it consumes (issue #638).
 *
 * One class and a V4 pact, because the writer overwrites the pair's file per class: a second class would
 * erase this one's interactions, and only V4 holds HTTP and messages side by side.
 *
 * The message pins only the fields `LoanStageEventConsumer` reads. `eventType` is the one it exists for: the
 * consumer never sees the `ce-type` header, so without the in-body copy every event is ignored. `asOf` is
 * the business date, read as UTC midnight.
 *
 * lending replays all of it in `LendingLoanBookPactProviderVerificationTest` (`@PactFolder`, on every PR) and
 * its broker twin.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-lending-service", pactVersion = PactSpecVersion.V4)
class LendingPactConsumerTest {

    @Pact(consumer = "openbank-anacredit-service", provider = LENDING)
    fun assessedLoan(builder: PactBuilder): V4Pact = builder
        .given("the loan book holds one active CZK loan assessed in stage 3 on 2020-06-30")
        .expectsToReceiveHttpInteraction("GET the loan book of a month end with that day's assessment") { i ->
            i.withRequest { it.method("GET").path(PATH).queryParameter("asOf", "2020-06-30") }
            i.willRespondWith { response ->
                response.status(200)
                response.header("Content-Type", "application/json")
                response.body(
                    newJsonBody { o ->
                        o.stringValue("asOf", "2020-06-30")
                        o.minArrayLike("loans", 1, 1) { l ->
                            l.uuid("loanId", UUID.fromString("0190a4c0-0000-7000-8000-00000000000a"))
                            l.uuid("counterpartyRef", UUID.fromString("0190a4c0-0000-7000-8000-000000000001"))
                            l.stringType("currency", "CZK")
                            l.decimalType("outstandingPrincipal", 2009.95)
                            l.stringMatcher("disbursedOn", ISO_DATE, "2020-01-15")
                            l.stringMatcher("maturityDate", ISO_DATE, "2020-08-15")
                            l.minArrayLike("remainingInstallments", 1, 1) { part ->
                                part.stringMatcher("dueDate", ISO_DATE, "2020-06-15")
                                part.decimalType("principal", 995.00)
                                part.decimalType("interest", 10.05)
                            }
                            l.`object`("assessmentAtAsOf") { a -> a.stringValue("stage", "STAGE_3") }
                        }
                    }.build(),
                )
            }
        }
        .toPact()

    @Pact(consumer = "openbank-anacredit-service", provider = LENDING)
    fun noIdentity(builder: PactBuilder): V4Pact = builder
        .given("no valid identity is presented")
        .expectsToReceiveHttpInteraction("GET the loan book without a token") { i ->
            i.withRequest { it.method("GET").path(PATH).queryParameter("asOf", "2020-06-30") }
            i.willRespondWith { it.status(401) }
        }
        .toPact()

    @Pact(consumer = "openbank-anacredit-service", provider = LENDING)
    fun stageChanged(builder: PactBuilder): V4Pact = builder
        .given("a loan has transitioned to a new IFRS 9 stage")
        .expectsToReceiveMessageInteraction("a loan.stage_changed event") { i ->
            i.withContents { c ->
                c.withContent(
                    newJsonBody { o ->
                        o.stringValue("eventType", "loan.stage_changed")
                        // A fixed example: a generated one would change the committed pact on every run.
                        o.uuid("loanId", UUID.fromString("0190a4c0-0000-7000-8000-00000000000a"))
                        o.stringType("newStage", "STAGE_2")
                        o.integerType("daysPastDue", 40)
                        o.stringMatcher("asOf", ISO_DATE, "2026-07-01")
                    }.build(),
                )
            }
        }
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
        val position = LendingLoanBookAdapter.toPosition(book.loans.single(), date)
        assertThat(position.defaulted).isTrue()
        assertThat(position.outstandingPrincipal).isEqualByComparingTo("2009.95")
        assertThat(position.arrearsAmount).isEqualByComparingTo("1005.05")
    }

    @Test
    @PactTestFor(pactMethod = "noIdentity")
    fun `the book is refused without a token`(server: MockServer) {
        given().baseUri(server.getUrl()).queryParam("asOf", "2020-06-30").get(PATH).then().statusCode(401)
    }

    @Test
    @PactTestFor(pactMethod = "stageChanged", providerType = ProviderType.ASYNCH)
    fun `the real consumer applies the loan stage_changed business date`(
        messages: List<V4Interaction.AsynchronousMessage>,
    ): Unit = runBlocking {
        val payload = messages.single().contents.contents.valueAsString()
        val objectMapper = ObjectMapper()
        val loanId = UUID.fromString(objectMapper.readTree(payload).path("loanId").asText())
        val projections = mockk<LoanStageProjectionRepository>()
        coEvery { projections.applyIfNewer(any()) } returns true
        val clock = Clock.fixed(Instant.parse("2026-07-15T12:00:00Z"), ZoneOffset.UTC)
        val consumer = LoanStageEventConsumer().also {
            it.projections = projections
            it.objectMapper = objectMapper
            it.clock = clock
            it.metrics = AnaCreditMetricsAdapter(SimpleMeterRegistry())
        }

        consumer.consume(payload)

        coVerify(exactly = 1) {
            projections.applyIfNewer(
                LoanStageProjection(
                    loanId = loanId,
                    stage = "STAGE_2",
                    daysPastDue = 40,
                    eventTimestamp = OffsetDateTime.parse("2026-07-01T00:00:00Z"),
                    updatedAt = OffsetDateTime.now(clock),
                ),
            )
        }
    }

    private companion object {
        const val LENDING = "openbank-lending-service"
        const val ISO_DATE = "\\d{4}-\\d{2}-\\d{2}"

        /** A literal: only the provider replay can show that lending serves it (#2290). */
        const val PATH = "/api/v1/lending/loan-book"
    }
}
