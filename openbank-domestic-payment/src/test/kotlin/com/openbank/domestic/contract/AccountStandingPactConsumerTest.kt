// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.contract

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
import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitSettlement
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.infrastructure.client.AccountBalanceDto
import com.openbank.domestic.infrastructure.client.AccountDto
import com.openbank.domestic.infrastructure.client.AccountErrorDto
import com.openbank.domestic.infrastructure.client.AccountServiceRestClient
import com.openbank.domestic.infrastructure.client.PaymentLimitClient
import com.openbank.domestic.infrastructure.client.PaymentLimitReservationDto
import com.openbank.domestic.infrastructure.client.PaymentLimitReservationRequestDto
import com.openbank.domestic.infrastructure.client.PaymentLimitRestClient
import com.openbank.domestic.infrastructure.client.toStandingLookup
import com.openbank.libs.domain.money.Money
import io.mockk.every
import io.mockk.mockk
import io.restassured.RestAssured.given
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Path
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.math.BigDecimal
import java.util.UUID

/**
 * Consumer contract for the account-service reads this rail makes before it moves money.
 *
 * The admission chain's standing step looks the debtor up by id, WITH `standing` (ADR-0374 D4).
 * The rail used to drop everything but `id` and `partyId`; a provider that stopped sending
 * `standing.mayDebit` would turn every domestic payment into a hold, so the field is pinned here.
 *
 * Settlement also resolves the payee IBAN (`findAccountIdByIban`, #19345 / #19366). A found
 * account must carry `id`. An unknown IBAN must answer 404 with code `ACCOUNT_NOT_FOUND`: a bare
 * 404 is treated as unavailable, and a changed code would let the payment through to settlement.
 * This class is the only domestic-payment writer of the account-service pact, so the IBAN
 * interactions live here rather than in a second consumer test that would overwrite the file.
 *
 * The expected path is a LITERAL and only the outgoing request is read off the client's `@Path`:
 * deriving both from the annotation would move them together and stay green against a route that
 * does not exist. The mock answers whatever is asked, so a wrong path is caught by the provider
 * replay only: account-service's `AccountPactFolderProviderVerificationTest` (the 200 and 404 legs)
 * and `AccountNegativeAuthProviderVerificationTest` (the 401 leg), both on a pull request.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class AccountStandingPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountWithStandingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET the debtor account with its standing before a domestic payment is admitted")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            // Only what the standing step reads. The seeded account is ACTIVE, so it may be debited.
            newJsonBody { o ->
                o.uuid("id", UUID.fromString(ACCOUNT_ID))
                o.uuid("partyId", UUID.fromString(OWNER_PARTY_ID))
                o.`object`("standing") { s -> s.booleanValue("mayDebit", true) }
                o.stringValue("status", "ACTIVE")
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountBalancePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an EUR primary account has a CZK balance pocket")
        .uponReceiving("GET available debtor funds before releasing a held domestic payment")
        .path("/api/v1/accounts/$POCKET_ACCOUNT_ID/balance")
        .method("GET")
        .query("currency=CZK")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.uuid("accountId", UUID.fromString(POCKET_ACCOUNT_ID))
                o.stringValue("currencyCode", "CZK")
                o.numberType("availableBalance", BigDecimal.ZERO)
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountMissingPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no account exists for the requested account")
        .uponReceiving("GET the standing of a debtor account that does not exist")
        .path("/api/v1/accounts/$MISSING_ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { o -> o.stringValue("code", "ACCOUNT_NOT_FOUND") }.build())
        .toPact()

    /**
     * The refusal half (ADR-0279): with no M2M identity account-service must answer 401, which the
     * standing step reads as "could not find out", never as "may debit".
     */
    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountByIbanPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET the account behind a domestic payee IBAN")
        .path("$IBAN_PATH_PREFIX$KNOWN_IBAN")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                // partyId is required by AccountDto even though settlement reads only id.
                o.uuid("id", UUID.fromString(ACCOUNT_ID))
                o.uuid("partyId", UUID.fromString(OWNER_PARTY_ID))
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountByUnknownIbanPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no account exists for the IBAN")
        .uponReceiving("GET a domestic payee IBAN account-service does not hold")
        .path("$IBAN_PATH_PREFIX$UNKNOWN_IBAN")
        .method("GET")
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.stringValue("code", "ACCOUNT_NOT_FOUND")
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountUnauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("GET the debtor account with its standing with no M2M identity is refused")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    /** ADR-0374 D5: the amount held for this payment, before it is submitted. */
    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitReservedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("POST a reservation of a domestic payment's part of the account's limits")
        .path(RESERVATIONS_PATH)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "Idempotency-Key" to NEW_PAYMENT_ID))
        .body(reservationRequest("100.00"))
        .willRespondWith()
        .status(201)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(reservation(NEW_PAYMENT_ID, "RESERVED"))
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitRefusedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("POST a reservation of a domestic payment over the per-payment limit")
        .path(RESERVATIONS_PATH)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "Idempotency-Key" to NEW_PAYMENT_ID))
        .body(reservationRequest("999999999.00"))
        .willRespondWith()
        .status(422)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { o -> o.stringValue("code", "PAYMENT_LIMIT_PER_PAYMENT") }.build())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitConfirmedPact(builder: PactDslWithProvider): RequestResponsePact =
        settlement(builder, "confirm", "CONFIRMED")

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitReleasedPact(builder: PactDslWithProvider): RequestResponsePact =
        settlement(builder, "release", "RELEASED")

    /**
     * The refusal half (ADR-0279): with no M2M identity the reservation POST must answer 401
     * before a hold is created. The standing GET 401 does not cover this money-path call.
     * Replayed by `AccountNegativeAuthProviderVerificationTest`.
     */
    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitUnauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given(NEGATIVE_AUTH_STATE)
        .uponReceiving("POST a domestic payment limit reservation with no M2M identity is refused")
        .path(RESERVATIONS_PATH)
        .method("POST")
        .headers(mapOf("Content-Type" to "application/json", "Idempotency-Key" to NEW_PAYMENT_ID))
        .body(reservationRequest("100.00"))
        .willRespondWith()
        .status(401)
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun limitNotReservedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("POST a release for a domestic payment that reserved nothing")
        .path("$RESERVATIONS_PATH/$UNRESERVED_PAYMENT_ID/release")
        .method("POST")
        .headers(mapOf("Idempotency-Key" to UNRESERVED_PAYMENT_ID))
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(newJsonBody { o -> o.stringValue("code", "PAYMENT_LIMIT_RESERVATION_NOT_FOUND") }.build())
        .toPact()

    private fun settlement(builder: PactDslWithProvider, verb: String, state: String) = builder
        .given("a domestic payment holds an open limit reservation")
        .uponReceiving("POST a $verb of a domestic payment's limit reservation")
        .path("$RESERVATIONS_PATH/$RESERVED_PAYMENT_ID/$verb")
        .method("POST")
        .headers(mapOf("Idempotency-Key" to RESERVED_PAYMENT_ID))
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(reservation(RESERVED_PAYMENT_ID, state))
        .toPact()

    private fun reservationRequest(amount: String) = newJsonBody { o ->
        o.stringValue("paymentId", NEW_PAYMENT_ID)
        o.numberValue("amount", BigDecimal(amount))
        o.stringValue("currency", "CZK")
    }.build()

    private fun reservation(paymentId: String, state: String) = newJsonBody { o ->
        o.stringValue("paymentId", paymentId)
        o.stringValue("accountId", ACCOUNT_ID)
        o.stringValue("state", state)
    }.build()

    /**
     * The rail's adapter over plain HTTP: Quarkus cannot build its REST client outside a running application.
     * Paths come off the real client interface, bodies go through its own DTOs.
     */
    private fun limitClient(mockServer: MockServer) = PaymentLimitClient(
        object : PaymentLimitRestClient {
            override fun reserve(accountId: UUID, idempotencyKey: String, request: PaymentLimitReservationRequestDto) =
                post(limitPathOnClient("reserve", accountId), idempotencyKey, request)

            override fun confirm(accountId: UUID, idempotencyKey: String, paymentId: UUID) =
                post(limitPathOnClient("confirm", accountId, paymentId), idempotencyKey)

            override fun release(accountId: UUID, idempotencyKey: String, paymentId: UUID) =
                post(limitPathOnClient("release", accountId, paymentId), idempotencyKey)

            private fun post(path: String, key: String, body: Any? = null): Uni<PaymentLimitReservationDto> {
                val request = given().baseUri(mockServer.getUrl()).accept("application/json")
                    .header("Idempotency-Key", key)
                if (body != null) request.contentType("application/json").body(mapper.writeValueAsString(body))
                val answer = request.post(path)
                val text = answer.body.asString()
                if (answer.statusCode < 400) {
                    return Uni.createFrom().item(mapper.readValue(text, PaymentLimitReservationDto::class.java))
                }
                val refused: Response = mockk {
                    every { status } returns answer.statusCode
                    every { readEntity(AccountErrorDto::class.java) } returns
                        mapper.readValue(text, AccountErrorDto::class.java)
                }
                return Uni.createFrom().failure(
                    mockk<WebApplicationException>(relaxed = true) { every { response } returns refused },
                )
            }
        },
    )

    private fun limitPathOnClient(methodName: String, accountId: UUID, paymentId: UUID? = null): String {
        val client = PaymentLimitRestClient::class.java
        val method = client.methods.single { it.name == methodName }
        return (client.getAnnotation(Path::class.java).value + method.getAnnotation(Path::class.java)?.value.orEmpty())
            .replace("{accountId}", accountId.toString())
            .replace("{paymentId}", paymentId.toString())
    }

    private fun domesticPayment(id: String, value: String = "100.00"): DomesticPayment = mockk {
        every { this@mockk.id } returns UUID.fromString(id)
        every { debtorAccountId } returns UUID.fromString(ACCOUNT_ID)
        every { amount } returns Money.of(BigDecimal(value), "CZK")
        every { currency } returns "CZK"
    }

    @Test
    @PactTestFor(pactMethod = "limitReservedPact")
    fun `a reservation is made for the debtor account under the payment's id`(mockServer: MockServer): Unit =
        runBlocking {
            assertThat(limitClient(mockServer).reserve(domesticPayment(NEW_PAYMENT_ID)))
                .isEqualTo(PaymentLimitAnswer.RESERVED)
        }

    @Test
    @PactTestFor(pactMethod = "limitRefusedPact")
    fun `a payment over a limit is refused with a code the rail knows`(mockServer: MockServer): Unit = runBlocking {
        assertThat(limitClient(mockServer).reserve(domesticPayment(NEW_PAYMENT_ID, "999999999.00")))
            .isEqualTo(PaymentLimitAnswer.OVER_LIMIT)
    }

    @Test
    @PactTestFor(pactMethod = "limitConfirmedPact")
    fun `an accepted payment confirms its reservation`(mockServer: MockServer): Unit = runBlocking {
        assertThat(limitClient(mockServer).confirm(domesticPayment(RESERVED_PAYMENT_ID)))
            .isEqualTo(PaymentLimitSettlement.DONE)
    }

    @Test
    @PactTestFor(pactMethod = "limitReleasedPact")
    fun `a payment that did not happen releases its reservation`(mockServer: MockServer): Unit = runBlocking {
        assertThat(limitClient(mockServer).release(domesticPayment(RESERVED_PAYMENT_ID)))
            .isEqualTo(PaymentLimitSettlement.DONE)
    }

    @Test
    @PactTestFor(pactMethod = "limitUnauthenticatedPact")
    fun `a reservation with no identity is refused with 401, never reserved`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl())
            .contentType("application/json")
            .header("Idempotency-Key", NEW_PAYMENT_ID)
            .body(
                PaymentLimitReservationRequestDto(
                    UUID.fromString(NEW_PAYMENT_ID),
                    BigDecimal("100.00"),
                    "CZK",
                ),
            )
            .post(limitPathOnClient("reserve", UUID.fromString(ACCOUNT_ID)))
            .then().statusCode(401)
    }

    @Test
    @PactTestFor(pactMethod = "limitNotReservedPact")
    fun `a release without a reservation is not a failure`(mockServer: MockServer): Unit = runBlocking {
        assertThat(limitClient(mockServer).release(domesticPayment(UNRESERVED_PAYMENT_ID)))
            .isEqualTo(PaymentLimitSettlement.NONE)
    }

    @Test
    @PactTestFor(pactMethod = "accountWithStandingPact")
    fun `the account lookup carries the standing the admission chain decides on`(mockServer: MockServer) {
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(accountPathOnClient(ACCOUNT_ID))
            .then().statusCode(200).extract().asString()

        val lookup = mapper.readValue(body, AccountDto::class.java).toStandingLookup(UUID.fromString(ACCOUNT_ID))

        assertThat(lookup)
            .isEqualTo(AccountStandingLookup.Known(UUID.fromString(OWNER_PARTY_ID), mayDebit = true, reason = null))
    }

    @Test
    @PactTestFor(pactMethod = "accountBalancePact")
    fun `the balance lookup carries the available amount and its currency`(mockServer: MockServer) {
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .queryParam(balanceCurrencyQueryName(), "CZK")
            .get(accountPathOnClient(POCKET_ACCOUNT_ID, "getBalance"))
            .then().statusCode(200).extract().asString()

        val balance = mapper.readValue(body, AccountBalanceDto::class.java)
        assertThat(balance.accountId).isEqualTo(UUID.fromString(POCKET_ACCOUNT_ID))
        assertThat(balance.currencyCode).isEqualTo("CZK")
        assertThat(requireNotNull(balance.availableBalance)).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    @PactTestFor(pactMethod = "accountMissingPact")
    fun `an unknown debtor account answers 404 with ACCOUNT_NOT_FOUND`(mockServer: MockServer) {
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(accountPathOnClient(MISSING_ACCOUNT_ID))
            .then().statusCode(404).extract().asString()

        assertThat(mapper.readTree(body).path("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND")
    }

    @Test
    @PactTestFor(pactMethod = "accountUnauthenticatedPact")
    fun `a lookup with no identity is refused with 401`(mockServer: MockServer) {
        given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(accountPathOnClient(ACCOUNT_ID))
            .then().statusCode(401)
    }

    @Test
    @PactTestFor(pactMethod = "accountByIbanPact")
    fun `a known payee IBAN resolves to the account id settlement books against`(mockServer: MockServer) {
        assertIbanClientPathMatchesContract(KNOWN_IBAN)
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(ibanPathOnClient(KNOWN_IBAN))
            .then().statusCode(200).extract().asString()

        val account = mapper.readValue(body, AccountDto::class.java)
        assertThat(account.id).isEqualTo(ACCOUNT_ID)
    }

    @Test
    @PactTestFor(pactMethod = "accountByUnknownIbanPact")
    fun `an unknown payee IBAN answers 404 with ACCOUNT_NOT_FOUND`(mockServer: MockServer) {
        assertIbanClientPathMatchesContract(UNKNOWN_IBAN)
        val body = given().baseUri(mockServer.getUrl()).accept("application/json")
            .get(ibanPathOnClient(UNKNOWN_IBAN))
            .then().statusCode(404).extract().asString()

        assertThat(mapper.readTree(body).path("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND")
    }

    /** The path the REAL client would call, read off its JAX-RS annotations. */
    private fun accountPathOnClient(accountId: String, methodName: String = "getById"): String {
        val root = AccountServiceRestClient::class.java.getAnnotation(Path::class.java).value
        val method = AccountServiceRestClient::class.java.methods.single { it.name == methodName }
        return (root + method.getAnnotation(Path::class.java).value).replace("{accountId}", accountId)
    }

    private fun ibanPathOnClient(iban: String): String {
        val root = AccountServiceRestClient::class.java.getAnnotation(Path::class.java).value
        val method = AccountServiceRestClient::class.java.methods.single { it.name == "getByIban" }
        return (root + method.getAnnotation(Path::class.java).value).replace("{iban}", iban)
    }

    private fun assertIbanClientPathMatchesContract(iban: String) {
        assertThat(ibanPathOnClient(iban))
            .describedAs("AccountServiceRestClient.getByIban no longer calls the path this pact pins")
            .isEqualTo("$IBAN_PATH_PREFIX$iban")
    }

    private fun balanceCurrencyQueryName(): String = AccountServiceRestClient::class.java.methods
        .single { it.name == "getBalance" }
        .parameters.single { it.isAnnotationPresent(QueryParam::class.java) }
        .getAnnotation(QueryParam::class.java).value

    private companion object {
        const val CONSUMER = "openbank-domestic-payment"
        const val PROVIDER = "openbank-account-service"

        /** Must match account-service's `AccountNegativeAuthProviderVerificationTest`. */
        const val NEGATIVE_AUTH_STATE = "no valid M2M identity is presented"

        /** Must match AccountPactFolderProviderVerificationTest's ACCOUNT_ID / OWNER_PARTY_ID. */
        const val ACCOUNT_ID = "11111111-2222-4333-8444-555555555555"
        const val POCKET_ACCOUNT_ID = "94444444-5555-4666-8777-888888888888"
        const val OWNER_PARTY_ID = "66666666-7777-4888-8999-aaaaaaaaaaaa"

        /** Never seeded on the provider side: the 404 leg leans on that. */
        const val MISSING_ACCOUNT_ID = "7d7d7d7d-0000-4000-8000-7d7d7d7d7d7d"

        /** Must match the IBAN seeded by `an account owned by a known party exists`. */
        const val KNOWN_IBAN = "CZ6508000000192000145399"

        /** The unknown IBAN vop-service and standing-order already use; no state seeds it. */
        const val UNKNOWN_IBAN = "CZ6508000000192000145981"

        /** LITERAL, retyped from account-service's `AccountResource` — never derived from the client. */
        const val IBAN_PATH_PREFIX = "/api/v1/accounts/iban/"

        /** LITERAL, retyped from account-service's `PaymentLimitReservationResource`. */
        const val RESERVATIONS_PATH = "/api/v1/accounts/$ACCOUNT_ID/payment-limit-reservations"
        const val NEW_PAYMENT_ID = "a1a1a1a1-0000-4000-8000-000000000001"

        /** Must match the reservation seeded by `a domestic payment holds an open limit reservation`. */
        const val RESERVED_PAYMENT_ID = "a1a1a1a1-0000-4000-8000-000000000002"

        /** Never seeded on the provider side. */
        const val UNRESERVED_PAYMENT_ID = "a1a1a1a1-0000-4000-8000-000000000003"

        // The rail's REST client ignores the fields it does not read; so must this test.
        private val mapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }
}
