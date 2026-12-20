// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.infrastructure.client.FactoringJournalFactory
import com.openbank.factoring.infrastructure.client.FactoringLedgerConfig
import com.openbank.libs.synthetic.SyntheticTaint
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The funding journal factoring posts to ledger-service. The body comes from the real
 * [FactoringJournalFactory], so a change to the journal changes the recorded pact.
 *
 * The provider replays the synthetic journal under the allowlisted Factoring service identity,
 * with the same account bindings as the request.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-ledger-service", pactVersion = PactSpecVersion.V3)
class FactoringLedgerPostJournalPactConsumerTest {
    // Accounts 1200, 4003 and 2100, seeded by the ledger's own migrations.
    private val config = FactoringLedgerConfig(
        receivable = UUID.fromString("a0000000-0000-0000-0000-000000001200"),
        feeIncome = UUID.fromString("a0000000-0000-0000-0000-000000004003"),
        depositControl = UUID.fromString("a0000000-0000-0000-0000-000000000002"),
        sellerAccount = UUID.fromString("77777777-7777-7777-7777-777777777777"),
        debtorAccount = UUID.fromString("88888888-8888-8888-8888-888888888888"),
        systemActor = UUID.fromString("00000000-0000-0000-0000-0000000000fa"),
    )

    private val receivable = Receivable.new(
        "11111111-1111-1111-1111-111111111111",
        "22222222-2222-2222-2222-222222222222",
        "seller",
        "12345678",
        "PACT-1",
        Money.czk("100000"),
        LocalDate.parse("2026-08-31"),
    )

    private val facility = Facility(
        receivable.facilityId,
        receivable.sellerId,
        Money.czk("100000"),
        FundingTerms(BigDecimal("0.8"), BigDecimal("0.01")),
    )

    private val fundingKey = "factoring:funding:${receivable.id}"

    private val operation = AccountingOperation(
        receivable.id,
        AccountingKind.FUNDING,
        receivable.id,
        receivable.id,
        Money.czk("80000"),
        "operator",
        LocalDate.parse("2026-07-01"),
        UUID.nameUUIDFromBytes(fundingKey.toByteArray()).toString(),
        fundingKey,
    )

    private val requestBody: String = ObjectMapper().registerKotlinModule()
        .writeValueAsString(FactoringJournalFactory.journal(operation, receivable, facility, config))

    private val requestHeaders = mapOf(
        "Content-Type" to "application/json",
        SyntheticTaint.KAFKA_HEADER to SyntheticTaint.TRUE_VALUE,
    )

    @Pact(consumer = "openbank-factoring-service", provider = "openbank-ledger-service")
    fun postsFundingJournal(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("Ledger trusts the named Factoring synthetic posting identity")
        .uponReceiving("POST a balanced CZK factoring funding journal")
        .path("/api/v1/journals")
        .method("POST")
        .headers(requestHeaders)
        .body(requestBody)
        .willRespondWith()
        .status(201)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("id")
                o.stringValue("transactionId", operation.transactionId)
                o.stringValue("status", "POSTED")
                o.booleanValue("synthetic", true)
            }.build(),
        )
        .toPact()

    @Pact(consumer = "openbank-factoring-service", provider = "openbank-ledger-service")
    fun rejectsJournalWithoutToken(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("POST a factoring funding journal with a missing or expired token")
        .path("/api/v1/journals")
        .method("POST")
        .headers(requestHeaders)
        .body(requestBody)
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "postsFundingJournal")
    fun `the ledger accepts the funding journal as posted`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).headers(requestHeaders).body(requestBody)
            .post("/api/v1/journals").then().statusCode(201)
            .body("id", notNullValue())
            .body("transactionId", equalTo(operation.transactionId))
            .body("status", equalTo("POSTED"))
            .body("synthetic", equalTo(true))
    }

    @Test
    @PactTestFor(pactMethod = "rejectsJournalWithoutToken")
    fun `the ledger refuses the journal without a valid identity`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).headers(requestHeaders).body(requestBody)
            .post("/api/v1/journals").then().statusCode(401)
    }
}
