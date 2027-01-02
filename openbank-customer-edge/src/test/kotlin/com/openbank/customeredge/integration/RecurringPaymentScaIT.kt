// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

private const val PERSON = "11111111-1111-4111-8111-111111111111"
private const val STRANGER = "22222222-2222-4222-8222-222222222222"
private const val FIRM = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
private const val PERSON_ACCOUNT = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val FIRM_ACCOUNT = "aaaaaaaa-aaaa-4aaa-8aaa-bbbbbbbbbbbb"
private const val OLD_ORDER = "ffffffff-ffff-4fff-8fff-ffffffffffff"
private const val CHALLENGE = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
private const val CONSUME = "/api/v1/sca/challenges/$CHALLENGE/consume"
private const val EVALUATE = "/api/v1/entities/$FIRM/signing/evaluate"
private const val ORDERS = "/api/v1/standing-orders"
private const val MANDATES = "/api/v1/sdd/mandates"
private const val BY_IBAN = "/api/v1/accounts/iban"
private const val LANDLORD = "CZ6508000000192000145399"
private const val OTHER_PAYEE = "CZ1203000000000778120207"
private const val ENERGY = "CZ12ZZZ12345678"
private const val ORDER = "standing order"
private const val MANDATE = "mandate"
private const val METRIC = "openbank.edge.recurring.sca"

/** Requests and stubs shared by the switched-on and the switched-off test. */
internal class RecurringCalls {
    val json = ObjectMapper()

    fun stubs() {
        BusinessApprovalStubs.reset()
        stub("GET", "/api/v1/parties/$PERSON", """{"legalName":"Jana"}""")
        stub("GET", "/api/v1/parties/$FIRM", """{"legalName":"Firma s.r.o."}""")
        stub(
            "GET",
            "/api/v1/parties/$PERSON/acting-for",
            """[{"partyId":"$FIRM","partyType":"COMPANY","status":"ACTIVE"}]""",
        )
        account(PERSON_ACCOUNT, PERSON)
        account(FIRM_ACCOUNT, FIRM)
        stub("GET", "$ORDERS/$OLD_ORDER", """{"id":"$OLD_ORDER","partyId":"$PERSON"}""")
        stub("POST", EVALUATE, """{"required":1,"trusted":false}""")
        BusinessApprovalStubs.stub("POST", ORDERS, 201, """{"id":"so-1","status":"ACTIVE"}""")
        BusinessApprovalStubs.stub("POST", MANDATES, 201, """{"id":"m-1","status":"ACTIVE"}""")
    }

    private fun stub(method: String, path: String, body: String) = BusinessApprovalStubs.stub(method, path, 200, body)

    private fun account(id: String, owner: String) = stub(
        "GET",
        "/api/v1/accounts/$id",
        """{"id":"$id","partyId":"$owner","accountNumber":"CZ5508000000001234567899"}""",
    )

    /** account-service's answer for the payee's IBAN; without this stub it is a 404. */
    fun payeeAccountOf(owner: String, iban: String = LANDLORD, status: Int = 200) = BusinessApprovalStubs.stub(
        "GET",
        "$BY_IBAN/$LANDLORD",
        status,
        """{"id":"$OLD_ORDER","partyId":"$owner","accountNumber":"$iban"}""",
    )

    /** sca-service's rule: the owner's challenge is spent once, and only on exactly what the device signed. */
    fun signed(amount: String?, currency: String?, creditor: String, owner: String = PERSON) {
        var spent = false
        BusinessApprovalStubs.stub("POST", CONSUME) { body ->
            val signed = mapOf("partyId" to owner, "amount" to amount, "currency" to currency, "creditor" to creditor)
                .filterValues { it != null }
            val stated = json.readTree(body).properties().associate { it.key to it.value.asText() }
            if (!spent && stated == signed) {
                spent = true
                200 to """{"status":"COMPLETED"}"""
            } else {
                409 to """{"code":"SCA_NOT_AUTHORISED"}"""
            }
        }
    }

    fun signedFor(kind: String) {
        if (kind == ORDER) signed("1500.00", "CZK", LANDLORD) else signed(null, null, ENERGY)
    }

    fun create(kind: String, challenge: Boolean, firm: Boolean = false, extra: String = ""): Pair<Int, JsonNode> {
        val account = if (firm) FIRM_ACCOUNT else PERSON_ACCOUNT
        val body = if (kind == ORDER) {
            """{"debitAccountId":"$account","creditorIban":"$LANDLORD","creditorName":"Pronajímatel",""" +
                """"amountMinorUnits":150000,"currency":"CZK","frequency":"MONTHLY","paymentType":"DOMESTIC"$extra}"""
        } else {
            """{"accountId":"$account","creditorName":"Energie a.s.","creditorIdentifier":"$ENERGY"}"""
        }
        return send(kind, body, challenge, firm)
    }

    fun send(kind: String, body: String, challenge: Boolean, firm: Boolean = false): Pair<Int, JsonNode> {
        val request = given().contentType("application/json").header("Idempotency-Key", "idem-1").body(body)
        if (challenge) request.header("X-SCA-Challenge-Id", CHALLENGE)
        if (firm) request.header("X-Acting-For", FIRM)
        val route = if (kind == ORDER) "standing-orders" else "sdd/mandates"
        val response = request.post("/customer/v1/$route").then().extract()
        return response.statusCode() to json.readTree(response.asString())
    }

    fun created(kind: String) = BusinessApprovalStubs.requests("POST", if (kind == ORDER) ORDERS else MANDATES)

    fun spends() = BusinessApprovalStubs.requests("POST", CONSUME)
}

/**
 * #15759 over real HTTP: a standing order or a direct-debit mandate that is created directly needs
 * the customer's SCA over exactly that amount and creditor. Measured by what reached the service
 * that creates it, not by the status alone.
 */
@QuarkusTest
@QuarkusTestResource(BusinessApprovalStubs::class, restrictToAnnotatedClass = true)
@TestProfile(RecurringPaymentScaIT.Enforced::class)
@TestSecurity(user = "customer:$PERSON", roles = ["ROLE_CUSTOMER"])
@OidcSecurity(claims = [Claim(key = "party_id", value = PERSON)])
class RecurringPaymentScaIT {

    class Enforced : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf("openbank.edge.recurring-sca.enforce" to "true")
    }

    private val calls = RecurringCalls()

    @BeforeEach
    fun stubs() = calls.stubs()

    private fun assertRefused(result: Pair<Int, JsonNode>, code: String, kind: String) {
        assertThat(result.first).isEqualTo(403)
        assertThat(result.second.path("code").asText()).isEqualTo(code)
        assertThat(calls.created(kind)).isEmpty()
    }

    @ParameterizedTest
    @CsvSource("$ORDER,false", "$ORDER,true", "$MANDATE,false", "$MANDATE,true")
    fun `without a challenge nothing is created, for a person and for a one-signature company`(
        kind: String,
        firm: Boolean,
    ) {
        assertRefused(calls.create(kind, challenge = false, firm = firm), "SCA_REQUIRED", kind)
        assertThat(calls.spends()).isEmpty()
    }

    @ParameterizedTest
    @CsvSource("$ORDER,false", "$ORDER,true", "$MANDATE,false", "$MANDATE,true")
    fun `the signature the app makes today creates it, and is spent once`(kind: String, firm: Boolean) {
        calls.signedFor(kind)

        assertThat(calls.create(kind, challenge = true, firm = firm).first).isEqualTo(201)
        assertThat(calls.created(kind)).hasSize(1)
        assertThat(calls.spends()).hasSize(1)
    }

    @ParameterizedTest
    @ValueSource(strings = [ORDER, MANDATE])
    fun `another person's challenge creates nothing`(kind: String) {
        if (kind == ORDER) {
            calls.signed("1500.00", "CZK", LANDLORD, owner = STRANGER)
        } else {
            calls.signed(null, null, ENERGY, owner = STRANGER)
        }
        assertRefused(calls.create(kind, challenge = true), "SCA_REJECTED", kind)
    }

    @ParameterizedTest
    @CsvSource("1499.99,CZK,$LANDLORD", "1500.00,EUR,$LANDLORD", "1500.00,CZK,$OTHER_PAYEE")
    fun `a signature over another amount, currency or payee creates no order`(
        amount: String,
        currency: String,
        creditor: String,
    ) {
        calls.signed(amount, currency, creditor)
        assertRefused(calls.create(ORDER, challenge = true), "SCA_REJECTED", ORDER)
    }

    @Test
    fun `a mandate needs a signature over its creditor and no amount`() {
        calls.signed(null, null, "CZ99ZZZ99999999")
        assertRefused(calls.create(MANDATE, challenge = true), "SCA_REJECTED", MANDATE)
        calls.signed("1500.00", "CZK", ENERGY)
        assertRefused(calls.create(MANDATE, challenge = true), "SCA_REJECTED", MANDATE)
    }

    @ParameterizedTest
    @ValueSource(strings = [ORDER, MANDATE])
    fun `a repeated call with the spent challenge and the same key creates nothing more`(kind: String) {
        calls.signedFor(kind)
        assertThat(calls.create(kind, challenge = true).first).isEqualTo(201)

        val (status, refusal) = calls.create(kind, challenge = true)
        assertThat(status).isEqualTo(403)
        assertThat(refusal.path("code").asText()).isEqualTo("SCA_REJECTED")
        assertThat(calls.created(kind)).hasSize(1)
    }

    @Test
    fun `a retry with a fresh signature carries the same key, so the order service can replay it`() {
        repeat(2) {
            calls.signedFor(ORDER)
            assertThat(calls.create(ORDER, challenge = true).first).isEqualTo(201)
        }
        assertThat(calls.created(ORDER).map { calls.json.readTree(it.body).path("idempotencyKey").asText() })
            .containsExactly("idem-1", "idem-1")
    }

    @Test
    fun `an edit that replaces an order needs its own signature`() {
        val replaces = ""","replacesStandingOrderId":"$OLD_ORDER""""
        assertRefused(calls.create(ORDER, challenge = false, extra = replaces), "SCA_REQUIRED", ORDER)

        calls.signedFor(ORDER)
        assertThat(calls.create(ORDER, challenge = true, extra = replaces).first).isEqualTo(201)
        val sent = calls.json.readTree(calls.created(ORDER).single().body)
        assertThat(sent.path("replacesStandingOrderId").asText()).isEqualTo(OLD_ORDER)
    }

    @ParameterizedTest
    @CsvSource("false,$PERSON", "true,$FIRM")
    fun `an order to the customer's own account is exempt once the bank confirms it`(firm: Boolean, owner: String) {
        calls.payeeAccountOf(owner)
        assertThat(calls.create(ORDER, challenge = false, firm = firm).first).isEqualTo(201)
        assertThat(calls.created(ORDER)).hasSize(1)
        assertThat(calls.spends()).isEmpty()
    }

    @Test
    fun `a person's own account is not the company's own account`() {
        calls.payeeAccountOf(PERSON)
        assertRefused(calls.create(ORDER, challenge = false, firm = true), "SCA_REQUIRED", ORDER)
    }

    @ParameterizedTest
    @CsvSource("$STRANGER,$LANDLORD,200", "$PERSON,$OTHER_PAYEE,200", "$PERSON,$LANDLORD,503")
    fun `anything but a clear confirmation needs the signature`(owner: String, iban: String, status: Int) {
        calls.payeeAccountOf(owner, iban, status)
        assertRefused(calls.create(ORDER, challenge = false), "SCA_REQUIRED", ORDER)
    }

    @Test
    fun `the request cannot claim the exemption itself`() {
        val claim = ""","scaExemption":"PSD2_RTS_ART15_OWN_ACCOUNT""""
        assertRefused(calls.create(ORDER, challenge = false, extra = claim), "SCA_REQUIRED", ORDER)
    }

    @Test
    fun `a mandate is never exempt and nobody looks its creditor up`() {
        calls.payeeAccountOf(PERSON)
        val body = """{"accountId":"$PERSON_ACCOUNT","creditorName":"Jana","creditorIdentifier":"$LANDLORD"}"""
        assertRefused(calls.send(MANDATE, body, challenge = false), "SCA_REQUIRED", MANDATE)
        assertThat(BusinessApprovalStubs.requests("GET", "$BY_IBAN/$LANDLORD")).isEmpty()
    }

    @Test
    fun `an order whose amount cannot be signed is refused before anything is spent`() {
        val body = """{"debitAccountId":"$PERSON_ACCOUNT","creditorIban":"$LANDLORD","creditorName":"P",""" +
            """"amountMinorUnits":"150000","currency":"CZK","frequency":"MONTHLY","paymentType":"DOMESTIC"}"""
        assertThat(calls.send(ORDER, body, challenge = true).first).isEqualTo(400)
        assertThat(calls.spends()).isEmpty()
        assertThat(calls.created(ORDER)).isEmpty()
    }
}

/** The default: every call behaves as before the switch existed, and is counted. */
@QuarkusTest
@QuarkusTestResource(BusinessApprovalStubs::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "customer:$PERSON", roles = ["ROLE_CUSTOMER"])
@OidcSecurity(claims = [Claim(key = "party_id", value = PERSON)])
class RecurringPaymentScaSwitchedOffIT {

    @Inject
    lateinit var meters: MeterRegistry

    private val calls = RecurringCalls()

    @BeforeEach
    fun stubs() = calls.stubs()

    private fun counted(kind: String, outcome: String): Double {
        val operation = if (kind == ORDER) "standingOrders.create" else "sdd.mandates.create"
        return meters.find(METRIC).tags("operation", operation, "outcome", outcome).counter()?.count() ?: 0.0
    }

    @ParameterizedTest
    @CsvSource("$ORDER,false", "$ORDER,true", "$MANDATE,false", "$MANDATE,true")
    fun `without a challenge it is created as today and counted`(kind: String, firm: Boolean) {
        val before = counted(kind, "would_refuse")

        assertThat(calls.create(kind, challenge = false, firm = firm).first).isEqualTo(201)
        assertThat(calls.created(kind)).hasSize(1)
        assertThat(counted(kind, "would_refuse") - before).isEqualTo(1.0)
    }

    @ParameterizedTest
    @ValueSource(strings = [ORDER, MANDATE])
    fun `a challenge that is sent anyway is not spent`(kind: String) {
        val before = counted(kind, "challenge_not_checked")

        assertThat(calls.create(kind, challenge = true).first).isEqualTo(201)
        assertThat(calls.spends()).isEmpty()
        assertThat(counted(kind, "challenge_not_checked") - before).isEqualTo(1.0)
    }

    @Test
    fun `an order to an own account is counted as exempt`() {
        calls.payeeAccountOf(PERSON)
        val before = counted(ORDER, "exempt")

        assertThat(calls.create(ORDER, challenge = false).first).isEqualTo(201)
        assertThat(counted(ORDER, "exempt") - before).isEqualTo(1.0)
    }

    @Test
    fun `a personal order the edge cannot read still reaches the order service`() {
        val body = """{"debitAccountId":"$PERSON_ACCOUNT","amountMinorUnits":"150000"}"""
        assertThat(calls.send(ORDER, body, challenge = false).first).isEqualTo(201)
        assertThat(calls.created(ORDER)).hasSize(1)
    }
}
