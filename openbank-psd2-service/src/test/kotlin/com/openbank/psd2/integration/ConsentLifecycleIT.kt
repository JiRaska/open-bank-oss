// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.psd2.application.port.out.ApprovalRequest
import com.openbank.psd2.application.port.out.ConsentAuthorisationStore
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID
import javax.sql.DataSource

/**
 * The consent lifecycle over real HTTP on both sides and a real database: a third party asks, the PSU decides
 * in sca-service, consent-service holds the result. The upstreams are a small stateful double of the
 * rules psd2 relies on; the contracts themselves are pinned by the pact tests.
 */
@QuarkusTest
@TestProfile(ConsentLifecycleIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_it")],
)
@QuarkusTestResource(value = ConsentLifecycleIT.Upstreams::class, restrictToAnnotatedClass = true)
class ConsentLifecycleIT {

    /** Confirmation of funds is off by default; payment initiation stays at its default, off. */
    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf("authz.enforce" to "false", "openbank.psd2.funds-confirmation.enabled" to "true")
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var authorisations: ConsentAuthorisationStore

    @BeforeEach
    fun fresh() {
        STATE.clear()
        execute("DELETE FROM consent_authorisation")
    }

    @Test
    fun `a consent becomes valid only through the PSU's approval`() {
        val created = create().then().statusCode(201)
            .header("ASPSP-SCA-Approach", equalTo("DECOUPLED"))
            .body("consentStatus", equalTo("received"))
            .extract().jsonPath()
        val id = created.getString("consentId")
        val authorisation = created.getString("_links.scaStatus.href")
        assertThat(STATE["consent.partyId"]).describedAs("the owner comes from the bank").isEqualTo(PARTY)
        assertThat(STATE["consent.granteeId"]).isEqualTo(TPP)
        assertThat(STATE["challenge.approvalRequestId"]).isEqualTo("psd2-consent:$id")

        request().get("/v1/consents/$id/status").then().statusCode(200).body("consentStatus", equalTo("received"))
        request().get(authorisation).then().statusCode(200).body("scaStatus", equalTo("started"))

        STATE["challenge.decision"] = "APPROVED"

        request().get(authorisation).then().statusCode(200).body("scaStatus", equalTo("finalised"))
        request().get("/v1/consents/$id/status").then().statusCode(200).body("consentStatus", equalTo("valid"))
        request().post("/v1/consents/$id/authorisations").then().statusCode(409)

        request().delete("/v1/consents/$id").then().statusCode(204)
        request().get("/v1/consents/$id/status").then().statusCode(200)
            .body("consentStatus", equalTo("revokedByPsu"))
    }

    @Test
    fun `with payment initiation off, a consent is still granted and withdrawn`() {
        // The profile above does not touch the payment switch, which is off by default.
        listOf("/v1/payments/domestic-cz", "/open-banking/v2/payments/domestic-cz").forEach { path ->
            request().contentType("application/json").header("Idempotency-Key", "${UUID.randomUUID()}")
                .header("Consent-ID", "${UUID.randomUUID()}")
                .body(PaymentUpstreams.order()).post(path).then().statusCode(503)
                .body("tppMessages[0].text", equalTo("Payment initiation is not available"))
        }
        assertThat(STATE).doesNotContainKey("challenge.approvalRequestId")

        val id = create().then().statusCode(201).extract().path<String>("consentId")
        STATE["challenge.decision"] = "APPROVED"
        request().get("/v1/consents/$id/status").then().statusCode(200).body("consentStatus", equalTo("valid"))
        request().delete("/v1/consents/$id").then().statusCode(204)
    }

    @Test
    fun `a consent the PSU refuses is rejected`() {
        val id = create().then().statusCode(201).extract().path<String>("consentId")
        STATE["challenge.decision"] = "REFUSED"

        request().post("/v1/consents/$id/authorisations").then().statusCode(409)
        request().get("/v1/consents/$id/status").then().statusCode(200).body("consentStatus", equalTo("rejected"))
    }

    @Test
    fun `the PSU is asked three times a day for one consent`() {
        val id = create().then().statusCode(201).extract().path<String>("consentId")
        repeat(2) { request().post("/v1/consents/$id/authorisations").then().statusCode(201) }

        request().post("/v1/consents/$id/authorisations").then().statusCode(429)
            .body("tppMessages[0].code", equalTo("ACCESS_EXCEEDED"))

        execute("UPDATE consent_authorisation SET created_at = created_at - INTERVAL '25 hours'")
        request().post("/v1/consents/$id/authorisations").then().statusCode(201)
    }

    @Test
    fun `simultaneous requests share one limit per TPP and PSU`(): Unit = runBlocking {
        val request = ApprovalRequest(TPP, PARTY)
        val granted = (1..30).map { async(Dispatchers.IO) { authorisations.reserve(request) } }.awaitAll()
        assertThat(granted.filterNotNull()).hasSize(10)

        create().then().statusCode(429)
        assertThat(STATE).doesNotContainKey("consent.status")
        assertThat(authorisations.reserve(request.copy(tppId = "another TPP"))).isNotNull()
        assertThat(authorisations.reserve(request.copy(partyId = "another PSU"))).isNotNull()

        authorisations.release(granted.filterNotNull().first())
        create().then().statusCode(201)
    }

    @Test
    fun `an unreachable upstream is a 503, and no receipt is given`() {
        STATE["sca.down"] = "true"
        create().then().statusCode(503)

        STATE.remove("sca.down")
        val id = create().then().statusCode(201).extract().path<String>("consentId")
        STATE["sca.down"] = "true"
        request().get("/v1/consents/$id/status").then().statusCode(503)
    }

    @Test
    fun `funds are confirmed only with an approved consent of that kind`() {
        val created = request().contentType("application/json").body("""{"account":{"iban":"$IBAN"}}""")
            .post("/v2/consents/confirmation-of-funds").then().statusCode(201)
            .body("consentStatus", equalTo("received")).extract().jsonPath()
        val id = created.getString("consentId")
        assertThat(STATE["consent.scopes"]).isEqualTo("""["FUNDS_CONFIRMATION"]""")

        confirm(id, "50.00").then().statusCode(401)
        // The account information endpoints do not know this consent, and ask nobody about it.
        request().get("/v1/consents/$id/status").then().statusCode(401)
        request().post("/v1/consents/$id/authorisations").then().statusCode(401)
        request().delete("/v1/consents/$id").then().statusCode(401)
        STATE["challenge.decision"] = "APPROVED"
        request().get(created.getString("_links.status.href")).then().statusCode(200)
            .body("consentStatus", equalTo("valid"))

        confirm(id, "100.50").then().statusCode(200).body("fundsAvailable", equalTo(true)).body("size()", equalTo(1))
        confirm(id, "100.51").then().statusCode(200).body("fundsAvailable", equalTo(false))
        request().header("Consent-ID", id).get("/v1/accounts").then().statusCode(401)
    }

    @Test
    fun `an account information consent confirms no funds`() {
        val id = create().then().statusCode(201).extract().path<String>("consentId")
        STATE["challenge.decision"] = "APPROVED"
        request().get("/v1/consents/$id/status").then().statusCode(200).body("consentStatus", equalTo("valid"))

        confirm(id, "1.00").then().statusCode(401)
        request().get("/v2/consents/confirmation-of-funds/$id/status").then().statusCode(401)
    }

    private fun confirm(consentId: String, amount: String) = request().header("Consent-ID", consentId)
        .contentType("application/json")
        .body("""{"account":{"iban":"$IBAN"},"instructedAmount":{"currency":"CZK","amount":$amount}}""")
        .post("/v1/funds-confirmations")

    @Test
    fun `an account the bank does not know creates nothing`() {
        create(iban = "CZ0000000000000000000009").then().statusCode(400)
        assertThat(STATE).doesNotContainKey("consent.status")
    }

    @Test
    fun `an authorisation of another consent is unknown`() {
        val id = create().then().statusCode(201).extract().path<String>("consentId")
        request().get("/v1/consents/$id/authorisations/${UUID.randomUUID()}").then().statusCode(404)
    }

    private fun execute(sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    private fun create(iban: String = IBAN) = request().contentType("application/json")
        .body(
            """{"access":{"accounts":[{"iban":"$iban"}],"balances":[{"iban":"$iban"}]},
                "recurringIndicator":true,"validUntil":"2099-01-01","frequencyPerDay":4}""",
        )
        .post("/v1/consents")

    private fun request(): RequestSpecification =
        given().header("X-TPP-ID", TPP).header("X-Request-ID", "${UUID.randomUUID()}")

    class Upstreams : QuarkusTestResourceLifecycleManager {
        private val json = jacksonObjectMapper()
        private var server: HttpServer? = null

        override fun start(): Map<String, String> {
            val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val base = "http://127.0.0.1:${http.address.port}"
            http.createContext("/") { exchange ->
                val text = exchange.requestBody.readAllBytes().decodeToString()
                val body = if (text.startsWith("{")) json.readTree(text) else json.createObjectNode()
                val (status, answer) = answer(base, exchange, body)
                val bytes = answer.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            http.start()
            server = http
            return listOf("consent-service", "account-service", "transaction-service", "sca-service")
                .associate { "quarkus.rest-client.$it.url" to base } + mapOf(
                "quarkus.oidc-client.auth-server-url" to "$base/realms/openbank",
                "quarkus.oidc-client.m2m.auth-server-url" to "$base/realms/openbank",
            )
        }

        override fun stop() {
            server?.stop(0)
        }

        private fun answer(base: String, exchange: HttpExchange, body: JsonNode): Pair<Int, String> {
            val path = exchange.requestURI.path
            return when {
                path.endsWith("/.well-known/openid-configuration") ->
                    200 to """{"issuer":"$base/realms/openbank","token_endpoint":"$base/realms/openbank/token"}"""
                path.endsWith("/token") ->
                    200 to """{"access_token":"it-token","token_type":"Bearer","expires_in":300}"""
                path.startsWith("/api/v1/accounts/") && path.endsWith("/$IBAN") ->
                    200 to """{"id":"$ACCOUNT","accountNumber":"$IBAN","partyId":"$PARTY","currencyCode":"CZK",
                        "accountType":"CURRENT","status":"ACTIVE",
                        "standing":{"mayDebit":true,"mayCredit":true}}"""
                path == "/api/v1/accounts/$ACCOUNT/balance" ->
                    200 to """{"accountId":"$ACCOUNT","currencyCode":"CZK","currentBalance":900.00,
                        "availableBalance":100.50}"""
                path.startsWith("/api/v1/sca/challenges") -> challenge(path, body)
                path.startsWith("/api/v1/consents") -> consent(exchange.requestMethod, path, body)
                else -> 404 to "{}"
            }
        }

        private fun challenge(path: String, body: JsonNode): Pair<Int, String> {
            if (STATE.containsKey("sca.down")) return 503 to "{}"
            if (!path.endsWith("/consume")) {
                STATE["challenge.approvalRequestId"] = body.at("/dynamicLinkingData/approvalRequestId").asText()
                return 201 to """{"id":"$CHALLENGE","status":"PENDING"}"""
            }
            return when {
                body.path("approvalRequestId").asText() != STATE["challenge.approvalRequestId"] -> 409 to "{}"
                STATE["challenge.decision"] == "REFUSED" -> 400 to """{"code":"VALIDATION_ERROR"}"""
                STATE["challenge.decision"] != "APPROVED" -> 400 to """{"code":"SCA_CHALLENGE_PENDING"}"""
                STATE.putIfAbsent("challenge.spent", "true") != null -> 409 to "{}"
                else -> 200 to """{"id":"$CHALLENGE","status":"COMPLETED","consumedAt":"2026-01-01T00:00:00Z"}"""
            }
        }

        private fun consent(method: String, path: String, body: JsonNode): Pair<Int, String> {
            when {
                method == "POST" && path == "/api/v1/consents" -> {
                    STATE["consent.partyId"] = body.path("partyId").asText()
                    STATE["consent.granteeId"] = body.path("granteeId").asText()
                    STATE["consent.status"] = "PENDING_SCA"
                    STATE["consent.scopes"] = body.path("scopes").toString()
                    return 201 to consent()
                }
                path.endsWith("/validate") -> {
                    val scope = "\"${body.path("requiredScope").asText()}\""
                    return 200 to """{"valid":${scope in STATE["consent.scopes"].orEmpty()}}"""
                }
                path.endsWith("/activate") ->
                    if (STATE.containsKey("challenge.spent")) STATE["consent.status"] = "ACTIVE" else return 422 to "{}"
                path.endsWith("/reject") -> STATE["consent.status"] = "REJECTED"
                method == "DELETE" -> STATE["consent.status"] = "REVOKED"
            }
            return 200 to consent()
        }

        private fun consent() =
            """{"id":"$CONSENT","partyId":"${STATE["consent.partyId"]}","granteeId":"${STATE["consent.granteeId"]}",
                "granteeType":"TPP","status":"${STATE["consent.status"]}","scopes":${STATE["consent.scopes"]},
                "accountIbans":["$IBAN"],"validTo":"2099-01-01T00:00:00Z"}"""
    }

    companion object {
        const val TPP = FakeTppRegistryRestClient.AUTHORIZED_TPP
        const val IBAN = "CZ6508000000192000145399"
        const val PARTY = "a0000000-0000-4000-8000-000000000001"
        const val ACCOUNT = "a0000000-0000-4000-8000-000000000002"
        const val CONSENT = "c0000000-0000-4000-8000-000000000009"
        const val CHALLENGE = "d0000000-0000-4000-8000-000000000009"

        val STATE = JvmTestState("consent")
    }
}
