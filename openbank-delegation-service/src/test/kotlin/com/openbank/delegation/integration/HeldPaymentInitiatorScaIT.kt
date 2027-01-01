// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import au.com.dius.pact.core.model.DefaultPactReader
import au.com.dius.pact.core.model.Pact
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.delegation.contract.HeldPaymentProviderFixture
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.UUID

/** The initiator's signature on a held payment, read from sca-service by the real client (#15759). */
@QuarkusTest
@TestSecurity(user = HeldPaymentProviderFixture.EDGE, roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
        Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = HeldPaymentProviderFixture.EDGE),
    ],
)
@QuarkusTestResource(BusinessSigningApiIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class HeldPaymentInitiatorScaIT {

    @Inject
    lateinit var mandates: SwitchableMandateDirectory

    @Inject
    lateinit var sca: SwitchableApprovalSca

    private val company = UUID.randomUUID()
    private lateinit var contracts: HeldPaymentProviderFixture

    @BeforeEach
    fun company() {
        contracts = HeldPaymentProviderFixture(mandates, sca).apply { twoSignatures(company) }
    }

    @AfterEach
    fun stopSca() = contracts.close()

    @Test
    fun `a signed mask holds a payment whose payee came from a payment session`() {
        val held = hold()
        assertThat(held.statusCode).describedAs(held.body.asString()).isEqualTo(HTTP_CREATED)
        assertThat(approvals()).containsExactly(held.jsonPath().getString("id"))
    }

    /** What a broker may do to the contract: the same number, written with fewer digits. */
    @Test
    fun `a contract written with fewer digits is replayed like the committed one`() {
        val broker = brokerCopy()
        contracts.claimedAndSigned(broker)
        val hold = HeldPaymentProviderFixture.holdRequest(broker)
        assertThat(hold.at("/payload/railRequest/amount").asText()).isEqualTo("120000")
        val held = HeldPaymentProviderFixture.post("/approval-requests", hold)
        assertThat(held.statusCode).describedAs(held.body.asString()).isEqualTo(HTTP_CREATED)
    }

    @Test
    fun `a signed mask holds nothing when the payee did not come from a payment session`() {
        assertRefused(hold(request = { remove("creditorFromPaymentSession") }), HTTP_FORBIDDEN, "SCA_NOT_VERIFIED")
    }

    @Test
    fun `the mask of another account holds nothing`() {
        val held = hold(challenge = { (path("linking") as ObjectNode).put("creditorIban", "CZ\u20265398") })
        assertRefused(held, HTTP_FORBIDDEN, "SCA_NOT_VERIFIED")
    }

    @Test
    fun `an answer that does not report what was signed holds nothing`() {
        assertRefused(hold(challenge = { remove("linking") }), HTTP_UNAVAILABLE, "SCA_UNAVAILABLE")
    }

    /** The committed contract with a shortened amount, a new submission and a new challenge. */
    private fun brokerCopy(): Pact {
        val request = HeldPaymentProviderFixture.holdRequest()
        val committed = File("../pacts/openbank-customer-edge-openbank-delegation-service.json").readText()
        val copy = committed
            .replace("\"amount\": 120000.00", "\"amount\": 120000")
            .replace(request.path("submissionKeyDigest").asText(), digest())
            .replace(request.path("submissionCorrelation").asText(), digest())
            .replace(request.at("/initiatorSignature/scaChallengeId").asText(), UUID.randomUUID().toString())
        return DefaultPactReader.loadPact(copy.byteInputStream())
    }

    /** Both requests of customer-edge, for a new submission and a new challenge. */
    private fun hold(request: ObjectNode.() -> Unit = {}, challenge: ObjectNode.() -> Unit = {}): Response {
        val id = UUID.randomUUID()
        contracts.answerChallenge(
            id,
            HeldPaymentProviderFixture.signedChallenge().put("id", id.toString()).apply(challenge),
        )
        val key = digest()
        val correlation = digest()
        fun ObjectNode.submission() = put("submissionKeyDigest", key).put("submissionCorrelation", correlation)
        val claim = HeldPaymentProviderFixture.claimRequest().submission()
        val claimed = post("/approval-requests/submissions/claim", claim)
        assertThat(claimed.jsonPath().getString("mode")).describedAs(claimed.body.asString()).isEqualTo("HELD")

        val body = HeldPaymentProviderFixture.holdRequest().submission()
        (body.path("initiatorSignature") as ObjectNode).put("scaChallengeId", id.toString())
        return post("/approval-requests", body.apply(request))
    }

    private fun post(path: String, body: ObjectNode) = HeldPaymentProviderFixture.post(path, body, company)

    private fun assertRefused(response: Response, status: Int, code: String) {
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(status)
        assertThat(response.jsonPath().getString("code")).isEqualTo(code)
        assertThat(approvals()).isEmpty()
    }

    private fun approvals(): List<String> = RestAssured.given()
        .get("/api/v1/entities/$company/approval-requests").then().statusCode(HTTP_OK)
        .extract().jsonPath().getList("data.id")

    private fun digest() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_UNAVAILABLE = 503
    }
}
