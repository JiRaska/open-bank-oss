// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.billing.infrastructure.client.RecordOnlyTransactionClient
import com.openbank.billing.infrastructure.client.RecordOnlyTransactionRequest
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.util.UUID

@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-transaction-service", pactVersion = PactSpecVersion.V3)
class BillingRecordOnlyPactConsumerTest {

    private val route = RecordOnlyTransactionClient::class.java.getAnnotation(Path::class.java).value
    private val request = RecordOnlyTransactionRequest(
        transactionId = UUID.fromString("12300000-0000-0000-0000-000000000001"),
        journalId = UUID.fromString("12300000-0000-0000-0000-000000000002"),
        accountId = UUID.fromString("12300000-0000-0000-0000-000000000003"),
        amount = BigDecimal("4.20"),
        currencyCode = "CZK",
        description = "Synthetic billing fee",
        side = "DEBIT",
        type = "FEE",
    )
    private val mapper = jacksonObjectMapper()
    private val body = mapper.writeValueAsString(request)

    @Pact(consumer = "openbank-billing-service", provider = "openbank-transaction-service")
    fun billingJournal(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a posted billing fee journal is available")
        .uponReceiving("record a posted billing fee as a transaction")
        .path(route)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(body)
        .willRespondWith()
        .status(201)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            mapper.writeValueAsString(
                mapOf("id" to request.transactionId, "journalId" to request.journalId, "producer" to "billing"),
            ),
        )
        .toPact()

    @Pact(consumer = "openbank-billing-service", provider = "openbank-transaction-service")
    fun billingJournalUnauthorized(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("reject an unauthenticated billing record-only request")
        .path(route)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json"))
        .body(body)
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "billingJournal")
    fun `record-only accepts the posted fee`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType("application/json").body(body)
            .post(route).then().statusCode(201)
    }

    @Test
    @PactTestFor(pactMethod = "billingJournalUnauthorized")
    fun `record-only refuses the fee without an identity`(server: MockServer) {
        given().baseUri(server.getUrl()).contentType("application/json").body(body)
            .post(route).then().statusCode(401)
    }
}
