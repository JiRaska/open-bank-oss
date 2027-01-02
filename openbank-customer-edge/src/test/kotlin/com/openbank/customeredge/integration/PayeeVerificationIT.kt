// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

private const val CUSTOMER = "11111111-1111-4111-8111-111111111111"
private const val FIRM = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
private const val OWN_ACCOUNT = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val FIRM_ACCOUNT = "aaaaaaaa-aaaa-4aaa-8aaa-bbbbbbbbbbbb"
private const val CHALLENGE = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
private const val CONSUME_PATH = "/api/v1/sca/challenges/$CHALLENGE/consume"
private const val VOP = "/api/v1/vop/verify"
private const val FOREIGN_IBAN = "DE89370400440532013000"
private const val SEPA = "sepa-payments"
private const val INSTANT = "sepa-instant"

/**
 * #15759 over real HTTP: the bank verifies the payee itself, the customer decides, and the device
 * signature covers what the bank found. Each property is measured by what reached sca-service and
 * the rail, not by the status alone.
 *
 * The sca-service stub enforces the real rule: a challenge is spent only when every field the edge
 * states equals the one the device signed.
 */
@QuarkusTest
@QuarkusTestResource(BusinessApprovalStubs::class, restrictToAnnotatedClass = true)
@TestProfile(PayeeVerificationIT.Enforced::class)
@TestSecurity(user = "customer:$CUSTOMER", roles = ["ROLE_CUSTOMER"])
@OidcSecurity(claims = [Claim(key = "party_id", value = CUSTOMER)])
class PayeeVerificationIT {

    class Enforced : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf("openbank.edge.payee-verification.enforce" to "true")
    }

    private val json = ObjectMapper()

    @BeforeEach
    fun stubs() {
        BusinessApprovalStubs.reset()
        stub("GET", "/api/v1/parties/$CUSTOMER", """{"legalName":"Jana"}""")
        stub("GET", "/api/v1/parties/$FIRM", """{"legalName":"Firma s.r.o."}""")
        stub(
            "GET",
            "/api/v1/parties/$CUSTOMER/acting-for",
            """[{"partyId":"$FIRM","partyType":"COMPANY","status":"ACTIVE"}]""",
        )
        account(OWN_ACCOUNT, CUSTOMER)
        account(FIRM_ACCOUNT, FIRM)
        listOf(SEPA, INSTANT).forEach {
            BusinessApprovalStubs.stub("POST", "/api/v1/$it", 201, """{"id":"pay-1","status":"RECEIVED"}""")
        }
        signed(null)
    }

    private fun stub(method: String, path: String, body: String) = BusinessApprovalStubs.stub(method, path, 200, body)

    private fun account(id: String, owner: String) = stub(
        "GET",
        "/api/v1/accounts/$id",
        """{"id":"$id","partyId":"$owner","accountNumber":"CZ6508000000192000145399"}""",
    )

    private fun bankSays(answer: String) = stub("POST", VOP, answer)

    /** What the device signed: the linking of an APPROVAL challenge, or null for a plain payment one. */
    private fun signed(
        linking: JsonNode?,
        amount: String = "120.00",
        creditor: String = FOREIGN_IBAN,
        purpose: String = if (linking == null) "PAYMENT" else "APPROVAL",
    ) = BusinessApprovalStubs.stub("POST", CONSUME_PATH) { body ->
        val stated = json.readTree(body)
        val matches = stated.path("amount").asText() == amount &&
            stated.path("creditor").asText() == creditor &&
            stated.path("approvalRequestId").asText("") == linking?.path("approvalRequestId")?.asText().orEmpty() &&
            stated.path("payloadSha256").asText("") == linking?.path("payloadSha256")?.asText().orEmpty()
        if (matches) {
            200 to """{"status":"COMPLETED","purpose":"$purpose"}"""
        } else {
            409 to """{"code":"SCA_NOT_AUTHORISED"}"""
        }
    }

    private fun pay(
        route: String,
        confirmation: String? = null,
        challenge: Boolean = true,
        firm: Boolean = false,
        change: (ObjectNode) -> Unit = {},
    ): Pair<Int, JsonNode> {
        val body = json.createObjectNode().apply {
            put("debtorAccountId", if (firm) FIRM_ACCOUNT else OWN_ACCOUNT)
            put("amount", "120.00")
            put("currency", "EUR")
            put("creditorIban", FOREIGN_IBAN)
            put("creditorName", "Erika Mustermann")
            confirmation?.let { put("payeeConfirmation", it) }
        }.also(change)
        val request = given().contentType("application/json").header("Idempotency-Key", "idem-1").body(body.toString())
        if (challenge) request.header("X-SCA-Challenge-Id", CHALLENGE)
        if (firm) request.header("X-Acting-For", FIRM)
        val response = request.post("/customer/v1/$route").then().extract()
        return response.statusCode() to json.readTree(response.asString())
    }

    private fun rail(route: String) = BusinessApprovalStubs.requests("POST", "/api/v1/$route")
    private fun spent() = BusinessApprovalStubs.requests("POST", CONSUME_PATH)

    @ParameterizedTest
    @ValueSource(strings = [SEPA, INSTANT])
    fun `a match needs no confirmation and the signature covers it`(route: String) {
        bankSays("""{"status":"match"}""")

        val (status, refusal) = pay(route, challenge = false)
        assertThat(status).isEqualTo(403)
        assertThat(refusal.path("code").asText()).isEqualTo("SCA_REQUIRED")
        assertThat(refusal.path("payeeVerification").path("outcome").asText()).isEqualTo("match")
        assertThat(refusal.path("payeeVerification").path("confirmationRequired").asBoolean()).isFalse()
        assertThat(refusal.path("scaLinking").path("purpose").asText()).isEqualTo("APPROVAL")

        signed(refusal.path("scaLinking"))
        assertThat(pay(route).first).isEqualTo(201)
        assertThat(json.readTree(spent().single().body).path("payloadSha256").asText()).matches("[0-9a-f]{64}")
        assertThat(rail(route)).hasSize(1)
        // The bank checked the payee it then paid.
        val checked = json.readTree(BusinessApprovalStubs.requests("POST", VOP).last().body)
        val paid = json.readTree(rail(route).single().body)
        assertThat(checked.path("creditorIban")).isEqualTo(paid.path("creditorIban"))
        assertThat(checked.path("creditorName")).isEqualTo(paid.path("creditorName"))
    }

    @ParameterizedTest
    @CsvSource(
        "$SEPA,close_match,",
        "$SEPA,no_match,",
        "$SEPA,no_data,no_scheme_connectivity",
        "$SEPA,no_data,lookup_unavailable",
        "$INSTANT,close_match,",
        "$INSTANT,no_match,",
        "$INSTANT,no_data,no_scheme_connectivity",
        "$INSTANT,no_data,lookup_unavailable",
    )
    fun `anything but a match stops until the customer confirms that exact result`(
        route: String,
        status: String,
        reason: String?,
    ) {
        bankSays("""{"status":"$status","reason":${reason?.let { "\"$it\"" }},"matchedName":"Erika Mustermannova"}""")
        val expected = when (reason) {
            "no_scheme_connectivity" -> "not_verifiable"
            "lookup_unavailable" -> "unavailable"
            else -> status
        }

        val (stopped, answer) = pay(route)
        assertThat(stopped).isEqualTo(409)
        assertThat(answer.path("code").asText()).isEqualTo("PAYEE_CONFIRMATION_REQUIRED")
        assertThat(answer.path("payeeVerification").path("outcome").asText()).isEqualTo(expected)
        // ADR-0171 section 6: the holder's name is shown for a close match only.
        assertThat(answer.path("payeeVerification").has("matchedName")).isEqualTo(status == "close_match")
        assertThat(spent()).isEmpty()
        assertThat(rail(route)).isEmpty()

        signed(answer.path("scaLinking"))
        assertThat(pay(route, confirmation = expected).first).isEqualTo(201)
        assertThat(rail(route)).hasSize(1)
        assertThat(rail(route).single().body).doesNotContain("payeeConfirmation")
    }

    @ParameterizedTest
    @ValueSource(strings = [SEPA, INSTANT])
    fun `a client cannot state the result itself`(route: String) {
        bankSays("""{"status":"no_match"}""")
        listOf("match", "MATCH", "not_verifiable", "true").forEach { claim ->
            val (status, answer) = pay(route, confirmation = claim) {
                it.put("payeeVerification", "match")
                it.put("outcome", "match")
            }
            assertThat(status).describedAs(claim).isEqualTo(409)
            assertThat(answer.path("payeeVerification").path("outcome").asText()).isEqualTo("no_match")
        }
        assertThat(spent()).isEmpty()
        assertThat(rail(route)).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = [SEPA, INSTANT])
    fun `a challenge that does not cover the result releases nothing`(route: String) {
        bankSays("""{"status":"no_match"}""")
        // An ordinary payment challenge over the right amount and payee: exactly what passed before.
        signed(null)
        val (status, answer) = pay(route, confirmation = "no_match")
        assertThat(status).isEqualTo(403)
        assertThat(answer.path("code").asText()).isEqualTo("SCA_REJECTED")
        assertThat(answer.path("scaLinking").path("payloadSha256").asText()).matches("[0-9a-f]{64}")

        // Signed for a match, then the bank answers no match and the customer confirms it.
        bankSays("""{"status":"match"}""")
        signed(pay(route, challenge = false).second.path("scaLinking"))
        bankSays("""{"status":"no_match"}""")
        assertThat(pay(route, confirmation = "no_match").first).isEqualTo(403)
        // Signed for one payee name, sent with another.
        bankSays("""{"status":"match"}""")
        assertThat(pay(route) { it.put("creditorName", "Someone Else") }.first).isEqualTo(403)
        assertThat(rail(route)).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = [SEPA, INSTANT])
    fun `a challenge of another purpose releases nothing even when its linking matches`(route: String) {
        bankSays("""{"status":"match"}""")
        signed(pay(route, challenge = false).second.path("scaLinking"), purpose = "PAYMENT")
        val (status, answer) = pay(route)
        assertThat(status).isEqualTo(403)
        assertThat(answer.path("code").asText()).isEqualTo("SCA_REJECTED")
        assertThat(rail(route)).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = [SEPA, INSTANT])
    fun `payee details the bank cannot read are an input error`(route: String) {
        BusinessApprovalStubs.stub("POST", VOP, 400, """{"error":"creditorIban"}""")
        val (status, answer) = pay(route, confirmation = "unavailable")
        assertThat(status).isEqualTo(400)
        assertThat(answer.path("code").asText()).isEqualTo("PAYEE_DETAILS_INVALID")
        assertThat(spent()).isEmpty()
        assertThat(rail(route)).isEmpty()
    }

    @ParameterizedTest
    @CsvSource("503,{}", "429,{}", "200,not-json", "200,{}", "200,{\"status\":\"verified\"}", quoteCharacter = '`')
    fun `an outage or an unreadable answer is unavailable, never a match, and never blocks for good`(
        vopStatus: Int,
        vopBody: String,
    ) {
        BusinessApprovalStubs.stub("POST", VOP, vopStatus, vopBody)
        val (status, answer) = pay(SEPA)
        assertThat(status).isEqualTo(409)
        assertThat(answer.path("payeeVerification").path("outcome").asText()).isEqualTo("unavailable")

        signed(answer.path("scaLinking"))
        assertThat(pay(SEPA, confirmation = "unavailable").first).isEqualTo(201)
    }

    @Test
    fun `a held company payment freezes the confirmed result for the co-signers`() {
        val entity = "/api/v1/entities/$FIRM"
        stub("POST", "$entity/signing/evaluate", """{"required":2,"eligibleSignerIds":[],"trusted":false}""")
        BusinessApprovalStubs.stub(
            "POST",
            "$entity/approval-requests",
            201,
            """{"id":"dddddddd-dddd-4ddd-8ddd-dddddddddddd","required":2}""",
        )
        bankSays("""{"status":"no_match"}""")

        val (stopped, answer) = pay(SEPA, firm = true)
        assertThat(stopped).isEqualTo(409)
        assertThat(BusinessApprovalStubs.requests("POST", "$entity/approval-requests")).isEmpty()

        signed(answer.path("scaLinking"))
        assertThat(pay(SEPA, confirmation = "no_match", firm = true).first).isEqualTo(202)
        val frozen = json.readTree(BusinessApprovalStubs.requests("POST", "$entity/approval-requests").single().body)
        assertThat(frozen.path("payload").path("payeeVerification").path("outcome").asText()).isEqualTo("no_match")
        assertThat(rail(SEPA)).isEmpty()
    }
}
