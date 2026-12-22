// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.factoring.infrastructure.client.FactoringRecordOnlyClient
import com.openbank.factoring.infrastructure.client.RecordOnlyRequest
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.util.UUID

/**
 * The funding CREDIT factoring records on transaction-service after the ledger posts the journal.
 * Same record-only shape as billing: a named producer identity, a posted synthetic journal, and a
 * 401 when no identity is presented.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-transaction-service", pactVersion = PactSpecVersion.V3)
class FactoringRecordOnlyPactConsumerTest {

    private val route = FactoringRecordOnlyClient::class.java.getAnnotation(Path::class.java).value
    private val request = RecordOnlyRequest(
        transactionId = UUID.fromString("12400000-0000-0000-0000-000000000001"),
        journalId = UUID.fromString("12400000-0000-0000-0000-000000000002"),
        accountId = UUID.fromString("f0000000-0000-4000-8000-000000000001"),
        side = "CREDIT",
        amount = BigDecimal("80000.00"),
        currencyCode = "CZK",
        type = "CREDIT",
        description = "Synthetic factoring funding",
    )
    private val mapper = jacksonObjectMapper()
    private val body = mapper.writeValueAsString(request)

    @Pact(consumer = "openbank-factoring-service", provider = "openbank-transaction-service")
    fun factoringJournal(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a posted factoring funding journal is available")
        .uponReceiving("record a posted factoring funding as a transaction")
        .path(route)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(body)
        .willRespondWith()
        .status(201)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            mapper.writeValueAsString(
                mapOf("id" to request.transactionId, "journalId" to request.journalId, "producer" to "factoring"),
            ),
        )
        .toPact()

    @Pact(consumer = "openbank-factoring-service", provider = "openbank-transaction-service")
    fun factoringJournalUnauthorized(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("reject an unauthenticated factoring record-only request")
        .path(route)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(body)
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "factoringJournal")
    fun `record-only accepts the posted funding`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType("application/json").body(body)
            .post(route).then().statusCode(201)
    }

    @Test
    @PactTestFor(pactMethod = "factoringJournalUnauthorized")
    fun `record-only refuses the funding without an identity`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType("application/json").body(body)
            .post(route).then().statusCode(401)
    }
}
