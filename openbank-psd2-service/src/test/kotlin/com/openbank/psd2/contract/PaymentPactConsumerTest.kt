// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.psd2.infrastructure.client.DomesticOrder
import com.openbank.psd2.infrastructure.client.DomesticPaymentRestClient
import com.openbank.psd2.infrastructure.client.InstantOrder
import com.openbank.psd2.infrastructure.client.PartyServiceRestClient
import com.openbank.psd2.infrastructure.client.SepaInstantRestClient
import com.openbank.psd2.infrastructure.client.SepaOrder
import com.openbank.psd2.infrastructure.client.SepaPaymentRestClient
import io.restassured.RestAssured.given
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.util.UUID
import kotlin.reflect.KClass

/**
 * Consumer contracts of a third party's payment (#15016): the payer's name, and the order and its status
 * at each payment service. The PSU's approval is in [ConsentApprovalPactConsumerTest]: a second class for the same
 * provider would overwrite the first one's pact file.
 *
 * Expected paths are LITERALS; only the outgoing ones are read off the client's `@Path` (#2290).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(pactVersion = PactSpecVersion.V3)
class PaymentPactConsumerTest {

    private val mapper = jacksonObjectMapper()

    private val domesticOrder = mapper.writeValueAsString(
        DomesticOrder(
            debtorAccountId = UUID.fromString("7a1c0000-0000-4000-8000-000000016003"),
            debtorAccountNumber = "1234567899",
            debtorBankCode = "0800",
            debtorName = "Synthetic Payer",
            creditorAccountNumber = "123456788",
            creditorBankCode = "0100",
            creditorName = "Synthetic Payee",
            amount = BigDecimal("250.00"),
            currency = "CZK",
            variableSymbol = "123",
            specificSymbol = null,
            constantSymbol = null,
            messageForPayee = null,
            priority = "STANDARD",
            endToEndId = E2E,
        ),
    )
    private val sepaOrder = mapper.writeValueAsString(
        SepaOrder("SCT", ACCOUNT, DEBTOR, "Synthetic Payer", CREDITOR, "Synthetic Payee", EUROS, "EUR", null, E2E),
    )
    private val instantOrder = mapper.writeValueAsString(
        InstantOrder(KEY, ACCOUNT, DEBTOR, "Synthetic Payer", CREDITOR, "Synthetic Payee", EUROS, "EUR", null, E2E),
    )

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-domestic-payment")
    fun domesticCreate(builder: PactDslWithProvider) =
        create(builder, "a domestic payment", "/api/v1/domestic-payments", domesticOrder, "id")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-domestic-payment")
    fun domesticGet(builder: PactDslWithProvider) =
        read(builder, "a domestic payment", "/api/v1/domestic-payments/$PAYMENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-domestic-payment")
    fun domesticFind(builder: PactDslWithProvider) =
        find(builder, "a domestic payment", "/api/v1/domestic-payments/third-party/$INITIATION")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-domestic-payment")
    fun domesticNone(builder: PactDslWithProvider) =
        none(builder, "a domestic payment", "/api/v1/domestic-payments/third-party/$ABSENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-domestic-payment")
    fun domesticRefused(builder: PactDslWithProvider) =
        refused(builder, "a domestic payment", "/api/v1/domestic-payments/$ABSENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-payment")
    fun sepaCreate(builder: PactDslWithProvider) =
        create(builder, "a SEPA payment", "/api/v1/sepa-payments", sepaOrder, "id")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-payment")
    fun sepaGet(builder: PactDslWithProvider) = read(builder, "a SEPA payment", "/api/v1/sepa-payments/$PAYMENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-payment")
    fun sepaFind(builder: PactDslWithProvider) =
        find(builder, "a SEPA payment", "/api/v1/sepa-payments/third-party/$INITIATION")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-payment")
    fun sepaNone(builder: PactDslWithProvider) =
        none(builder, "a SEPA payment", "/api/v1/sepa-payments/third-party/$ABSENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-payment")
    fun sepaRefused(builder: PactDslWithProvider) = refused(builder, "a SEPA payment", "/api/v1/sepa-payments/$ABSENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-instant")
    fun instantCreate(builder: PactDslWithProvider) =
        create(builder, "an instant payment", "/api/v1/sepa-instant", instantOrder, "paymentId")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-instant")
    fun instantGet(builder: PactDslWithProvider) = read(builder, "an instant payment", "/api/v1/sepa-instant/$PAYMENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-instant")
    fun instantFind(builder: PactDslWithProvider) =
        find(builder, "an instant payment", "/api/v1/sepa-instant/third-party/$INITIATION")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-instant")
    fun instantNone(builder: PactDslWithProvider) =
        none(builder, "an instant payment", "/api/v1/sepa-instant/third-party/$ABSENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-sepa-instant")
    fun instantRefused(builder: PactDslWithProvider) =
        refused(builder, "an instant payment", "/api/v1/sepa-instant/$ABSENT")

    @Pact(consumer = "openbank-psd2-service", provider = "openbank-party-service")
    fun payerName(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an active individual can pay through psd2-service")
        .uponReceiving("GET the name of the payer of a third-party payment")
        .path("/api/v1/parties/$PAYER/payer-name")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(newJsonBody { it.stringType("legalName", "Synthetic Payer") }.build())
        .toPact()

    @Test
    @PactTestFor(providerName = "openbank-domestic-payment", pactMethod = "domesticCreate")
    fun `a domestic order is accepted`(server: MockServer) =
        assertCreated(server, DomesticPaymentRestClient::class, domesticOrder, "id")

    @Test
    @PactTestFor(providerName = "openbank-domestic-payment", pactMethod = "domesticGet")
    fun `a domestic payment has a status`(server: MockServer) = assertRead(server, DomesticPaymentRestClient::class)

    @Test
    @PactTestFor(providerName = "openbank-sepa-payment", pactMethod = "sepaCreate")
    fun `a SEPA order is accepted`(server: MockServer) =
        assertCreated(server, SepaPaymentRestClient::class, sepaOrder, "id")

    @Test
    @PactTestFor(providerName = "openbank-sepa-payment", pactMethod = "sepaGet")
    fun `a SEPA payment has a status`(server: MockServer) = assertRead(server, SepaPaymentRestClient::class)

    @Test
    @PactTestFor(providerName = "openbank-sepa-instant", pactMethod = "instantCreate")
    fun `an instant order is accepted`(server: MockServer) =
        assertCreated(server, SepaInstantRestClient::class, instantOrder, "paymentId")

    @Test
    @PactTestFor(providerName = "openbank-sepa-instant", pactMethod = "instantGet")
    fun `an instant payment has a status`(server: MockServer) = assertRead(server, SepaInstantRestClient::class)

    @Test
    @PactTestFor(providerName = "openbank-domestic-payment", pactMethod = "domesticFind")
    fun `a domestic payment of an earlier attempt is found`(server: MockServer) =
        assertFound(server, DomesticPaymentRestClient::class, INITIATION, "FOUND")

    @Test
    @PactTestFor(providerName = "openbank-domestic-payment", pactMethod = "domesticNone")
    fun `a domestic payment that was never created is unknown`(server: MockServer) =
        assertFound(server, DomesticPaymentRestClient::class, ABSENT, "UNKNOWN")

    @Test
    @PactTestFor(providerName = "openbank-sepa-payment", pactMethod = "sepaFind")
    fun `a SEPA payment of an earlier attempt is found`(server: MockServer) =
        assertFound(server, SepaPaymentRestClient::class, INITIATION, "FOUND")

    @Test
    @PactTestFor(providerName = "openbank-sepa-payment", pactMethod = "sepaNone")
    fun `a SEPA payment that was never created is unknown`(server: MockServer) =
        assertFound(server, SepaPaymentRestClient::class, ABSENT, "UNKNOWN")

    @Test
    @PactTestFor(providerName = "openbank-sepa-instant", pactMethod = "instantFind")
    fun `an instant payment of an earlier attempt is found`(server: MockServer) =
        assertFound(server, SepaInstantRestClient::class, INITIATION, "FOUND")

    @Test
    @PactTestFor(providerName = "openbank-sepa-instant", pactMethod = "instantNone")
    fun `an instant payment that was never created is unknown`(server: MockServer) =
        assertFound(server, SepaInstantRestClient::class, ABSENT, "UNKNOWN")

    @Test
    @PactTestFor(providerName = "openbank-domestic-payment", pactMethod = "domesticRefused")
    fun `a domestic payment psd2-service did not initiate reads as absent`(server: MockServer) =
        assertRefused(server, DomesticPaymentRestClient::class)

    @Test
    @PactTestFor(providerName = "openbank-sepa-payment", pactMethod = "sepaRefused")
    fun `a SEPA payment psd2-service did not initiate reads as absent`(server: MockServer) =
        assertRefused(server, SepaPaymentRestClient::class)

    @Test
    @PactTestFor(providerName = "openbank-sepa-instant", pactMethod = "instantRefused")
    fun `an instant payment psd2-service did not initiate reads as absent`(server: MockServer) =
        assertRefused(server, SepaInstantRestClient::class)

    @Test
    @PactTestFor(providerName = "openbank-party-service", pactMethod = "payerName")
    fun `the payer has a name`(server: MockServer) {
        val path = base(PartyServiceRestClient::class) + path(PartyServiceRestClient::class, "payerName")
        val name = given().baseUri(server.getUrl()).get(path.replace("{id}", PAYER))
            .then().statusCode(200).extract().path<String>("legalName")
        assertThat(name).isEqualTo("Synthetic Payer")
    }

    private fun create(
        builder: PactDslWithProvider,
        what: String,
        path: String,
        order: String,
        id: String,
    ): RequestResponsePact = builder
        .given("psd2-service may initiate $what")
        .uponReceiving("POST $what the PSU approved at a third party")
        .path(path)
        .method("POST")
        .headers(JSON + ("Idempotency-Key" to KEY))
        .body(order)
        .willRespondWith()
        .status(201)
        .headers(JSON)
        .body(newJsonBody { it.stringMatcher(id, UUID_SHAPE, PAYMENT) }.build())
        .toPact()

    private fun find(builder: PactDslWithProvider, what: String, path: String): RequestResponsePact = builder
        .given("$what initiated by psd2-service exists")
        .uponReceiving("GET $what by its third-party initiation")
        .path(path)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(
            newJsonBody { o ->
                o.stringValue("outcome", "FOUND")
                o.stringMatcher("paymentId", UUID_SHAPE, PAYMENT)
            }.build(),
        )
        .toPact()

    private fun none(builder: PactDslWithProvider, what: String, path: String): RequestResponsePact = builder
        .given("psd2-service may initiate $what")
        .uponReceiving("GET $what by a third-party initiation that created none")
        .path(path)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(newJsonBody { it.stringValue("outcome", "UNKNOWN") }.build())
        .toPact()

    private fun read(builder: PactDslWithProvider, what: String, path: String): RequestResponsePact = builder
        .given("$what initiated by psd2-service exists")
        .uponReceiving("GET the status of $what initiated at a third party")
        .path(path)
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(JSON)
        .body(newJsonBody { it.stringType("status", "RECEIVED") }.build())
        .toPact()

    /** Another customer's payment gets the same answer, so its existence is not confirmed. */
    private fun refused(builder: PactDslWithProvider, what: String, path: String): RequestResponsePact = builder
        .given("$what initiated by psd2-service exists")
        .uponReceiving("GET the status of $what that psd2-service did not initiate")
        .path(path)
        .method("GET")
        .willRespondWith()
        .status(404)
        .toPact()

    private fun assertCreated(server: MockServer, client: KClass<*>, order: String, id: String) {
        val created = given().baseUri(server.getUrl()).contentType(JSON_TYPE).header("Idempotency-Key", KEY)
            .body(order).post(base(client)).then().statusCode(201).extract().path<String>(id)
        assertThat(created).isEqualTo(PAYMENT)
    }

    private fun assertRead(server: MockServer, client: KClass<*>) {
        val status = given().baseUri(server.getUrl())
            .get(base(client) + path(client, "get").replace("{paymentId}", PAYMENT))
            .then().statusCode(200).extract().path<String>("status")
        assertThat(status).isEqualTo("RECEIVED")
    }

    private fun assertRefused(server: MockServer, client: KClass<*>) {
        given().baseUri(server.getUrl())
            .get(base(client) + path(client, "get").replace("{paymentId}", ABSENT))
            .then().statusCode(404)
    }

    private fun assertFound(server: MockServer, client: KClass<*>, initiation: String, outcome: String) {
        val answer = given().baseUri(server.getUrl())
            .get(base(client) + path(client, "find").replace("{initiationId}", initiation))
            .then().statusCode(200).extract().path<String>("outcome")
        assertThat(answer).isEqualTo(outcome)
    }

    private fun base(client: KClass<*>): String = client.java.getAnnotation(Path::class.java).value

    private fun path(client: KClass<*>, method: String): String =
        client.java.methods.single { it.name == method }.getAnnotation(Path::class.java).value

    private companion object {
        const val JSON_TYPE = "application/json"
        val JSON = mapOf("Content-Type" to JSON_TYPE)
        const val UUID_SHAPE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

        /** Seeded by the providers under these exact ids. */
        const val PAYMENT = "c5016001-0000-4000-8000-000000000002"
        const val INITIATION = "c5016001-0000-4000-8000-000000000003"
        const val ABSENT = "c5016001-0000-4000-8000-000000000009"
        const val PAYER = "c5016003-0000-4000-8000-000000000001"

        const val KEY = "psd2-payment:c5016001-0000-4000-8000-000000000001"
        const val E2E = "c5016001000040008000000000000001"
        const val DEBTOR = "CZ6508000000192000145399"
        const val CREDITOR = "DE89370400440532013000"
        val EUROS = BigDecimal("250.00")
        val ACCOUNT: UUID = UUID.fromString("c5016002-0000-4000-8000-000000000001")
    }
}
