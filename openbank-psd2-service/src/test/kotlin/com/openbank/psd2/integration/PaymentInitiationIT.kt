// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.integration

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.psd2.application.port.out.PaymentInitiationStore
import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.InitiationState
import com.openbank.psd2.domain.model.Payer
import com.openbank.psd2.domain.model.PaymentInstruction
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.integration.PaymentUpstreams.Companion.CREDITOR
import com.openbank.psd2.integration.PaymentUpstreams.Companion.DEBTOR
import com.openbank.psd2.integration.PaymentUpstreams.Companion.STATE
import com.openbank.psd2.integration.PaymentUpstreams.Companion.order
import io.quarkus.redis.datasource.RedisDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/** A third party's domestic payment over real HTTP on both sides and a real database (#15016). */
@QuarkusTest
@TestProfile(PaymentInitiationIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_it")],
)
@QuarkusTestResource(value = PaymentUpstreams::class, restrictToAnnotatedClass = true)
class PaymentInitiationIT {

    /** Payment initiation is off by default. */
    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf("authz.enforce" to "false", "openbank.psd2.payment-initiation.enabled" to "true")
    }

    @Inject
    lateinit var store: PaymentInitiationStore

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var redis: RedisDataSource

    @BeforeEach
    fun fresh() {
        STATE.clear()
        // Every test here uses one TPP and one payer, who share the limit on unapproved payments.
        change("UPDATE payment_initiation SET created_at = created_at - INTERVAL '25 hours'")
    }

    @Test
    fun `money moves only after the PSU approves, and once`() {
        val created = initiate().then().statusCode(201).header("ASPSP-SCA-Approach", equalTo("DECOUPLED"))
            .body("transactionStatus", equalTo("RCVD")).extract().jsonPath()
        val id = created.getString("paymentId")
        val authorisation = created.getString("_links.scaStatus.href")

        status(id, "RCVD")
        request().get(authorisation).then().statusCode(200).body("scaStatus", equalTo("started"))
        assertThat(STATE).doesNotContainKey("rail.total")

        STATE["decision"] = "APPROVED"
        STATE["rail.status"] = "SENT_TO_CLEARING"
        status(id, "PDNG")
        STATE["rail.status"] = "SETTLED"
        status(id, "ACSC")
        request().get(authorisation).then().statusCode(200).body("scaStatus", equalTo("finalised"))

        assertThat(STATE["rail.total"]).isEqualTo("250.00")
        val sent = jacksonObjectMapper().readTree(STATE["order"])
        assertThat(sent.path("debtorName").asText()).isEqualTo("Synthetic Payer")
        assertThat(sent.path("debtorAccountId").asText()).isEqualTo(PaymentUpstreams.ACCOUNT)
        assertThat(sent.path("debtorAccountNumber").asText()).isEqualTo("19-2000145399")
        assertThat(sent.path("debtorBankCode").asText()).isEqualTo("0800")
        assertThat(sent.path("creditorAccountNumber").asText()).isEqualTo("123456788")
    }

    @Test
    fun `a payment the PSU refuses moves nothing`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "REFUSED"

        status(id, "RJCT")
        assertThat(STATE).doesNotContainKey("rail.total")
    }

    @Test
    fun `a lost answer is a 503, never a settled payment, and the retry pays no second time`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"
        STATE["rail.loseAnswer"] = "true"

        request().get("/v1/payments/domestic-cz/$id/status").then().statusCode(503)
        status(id, "ACSC")
        assertThat(STATE["rail.total"]).isEqualTo("250.00")
    }

    @Test
    fun `ten payments the payer did not approve are the most a TPP gets in a day, approved ones do not count`() {
        val paid = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"
        status(paid, "ACSC")
        STATE.remove("decision")

        val answers = runBlocking {
            (1..14).map { async(Dispatchers.IO) { initiate().statusCode } }.awaitAll()
        }
        assertThat(answers.groupingBy { it }.eachCount()).isEqualTo(mapOf(201 to 10, 429 to 4))

        change("UPDATE payment_initiation SET created_at = created_at - INTERVAL '25 hours'")
        initiate().then().statusCode(201)
    }

    @Test
    fun `a restricted account pays nothing`() {
        STATE["account.mayDebit"] = "false"

        initiate().then().statusCode(400)
        assertThat(STATE).doesNotContainKey("rail.total")
    }

    @Test
    fun `an account frozen after the request is not debited, and cannot start a payment`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"
        STATE["account.status"] = "FROZEN"

        status(id, "RJCT")
        initiate().then().statusCode(400)
        assertThat(STATE).doesNotContainKey("rail.total")
    }

    @Test
    fun `an account frozen after the answer was lost still shows the payment that was made`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"
        STATE["rail.loseAnswer"] = "true"
        request().get("/v1/payments/domestic-cz/$id/status").then().statusCode(503)

        STATE["account.status"] = "FROZEN"
        status(id, "ACSC")
        assertThat(STATE["rail.total"]).isEqualTo("250.00")
    }

    @Test
    fun `the third party reads the status and nothing else the rail says`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"
        STATE["rail.status"] = "RECEIVED"

        request().get("/v1/payments/domestic-cz/$id/status").then().statusCode(200)
            .body("$", equalTo(mapOf("transactionStatus" to "PDNG")))
    }

    @Test
    fun `the audit trail names the TPP, consent and approval of every step and cannot be rewritten`() {
        val consent = "${UUID.randomUUID()}"
        val id = initiate(consent = consent).then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"
        status(id, "ACSC")

        val trail = "FROM payment_initiation_audit WHERE initiation_id = '$id'"
        assertThat(strings("SELECT state $trail ORDER BY id"))
            .containsExactly("AWAITING_PSU", "AWAITING_PSU", "APPROVED", "SUBMITTED")
        assertThat(strings("SELECT DISTINCT tpp_id || '|' || consent_id $trail"))
            .containsExactly("${FakeTppRegistryRestClient.AUTHORIZED_TPP}|$consent")
        assertThat(strings("SELECT DISTINCT challenge_id::text $trail AND state <> 'AWAITING_PSU'"))
            .hasSize(1).doesNotContainNull()
        assertThat(strings("SELECT rail_payment_id::text $trail AND state = 'SUBMITTED'")).doesNotContainNull()
        val sent = "FROM payment_event_outbox WHERE aggregate_id = '$id'"
        assertThat(strings("SELECT event_type $sent ORDER BY id"))
            .containsExactly("PSD2_PAYMENT_REQUESTED", "PSD2_PAYMENT_APPROVED", "PSD2_PAYMENT_SUBMITTED")
        assertThat(strings("SELECT DISTINCT payload::json ->> 'consentId' $sent")).containsExactly(consent)
        assertThat(strings("SELECT payload $sent")).allSatisfy {
            assertThat(it).doesNotContain(PaymentUpstreams.DEBTOR, PaymentUpstreams.CREDITOR, "Synthetic")
        }
        listOf("UPDATE payment_initiation_audit SET tpp_id = 'x'", "DELETE FROM payment_initiation_audit").forEach {
            assertThatThrownBy { change(it) }.hasMessageContaining("append-only")
        }
    }

    @Test
    fun `many simultaneous status reads pay once`(): Unit = runBlocking {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        STATE["decision"] = "APPROVED"

        val answers = (1..12).map {
            async(Dispatchers.IO) { request().get("/v1/payments/domestic-cz/$id/status").statusCode() }
        }.awaitAll()

        assertThat(answers).containsOnly(200)
        assertThat(STATE["rail.total"]).isEqualTo("250.00")
    }

    @Test
    fun `the request id stays taken when the cache is lost`() {
        val requestId = "${UUID.randomUUID()}"
        val id = initiate(requestId = requestId).then().statusCode(201).extract().path<String>("paymentId")
        redis.flushall()

        initiate(requestId = requestId).then().statusCode(201).body("paymentId", equalTo(id))
        redis.flushall()
        initiate(requestId = requestId, body = order("9999.00")).then().statusCode(409)
            .body("tppMessages[0].code", equalTo("IDEMPOTENCY_KEY_REUSED"))
    }

    @Test
    fun `another product and an unknown payment are not found`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")

        request().get("/v1/payments/sepa-credit-transfers/$id/status").then().statusCode(404)
        request().get("/v1/payments/domestic-cz/${UUID.randomUUID()}/status").then().statusCode(404)
    }

    @Test
    fun `only one holder advances a payment, and a lapsed or foreign claim changes nothing`(): Unit = runBlocking {
        val stored = checkNotNull(store.addOrGet(initiation("claim-${UUID.randomUUID()}")))

        val claims = (1..10).map { async(Dispatchers.IO) { store.claim(stored.id) } }.awaitAll().filterNotNull()
        assertThat(claims).hasSize(1)

        store.release(claims.single())
        assertThatThrownBy { runBlocking { store.advance(claims.single(), InitiationState.APPROVED) } }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(store.find(stored.id)?.state).isEqualTo(InitiationState.AWAITING_PSU)
    }

    @Test
    fun `simultaneous copies of one request become one payment`(): Unit = runBlocking {
        val requestId = "copies-${UUID.randomUUID()}"

        val ids = (1..10).map { async(Dispatchers.IO) { store.addOrGet(initiation(requestId))?.id } }.awaitAll()

        assertThat(ids.toSet()).hasSize(1).doesNotContainNull()
    }

    @Test
    fun `the first challenge attached to a payment stays`(): Unit = runBlocking {
        val stored = checkNotNull(store.addOrGet(initiation("challenge-${UUID.randomUUID()}")))
        val first = store.attachChallenge(stored.id, UUID.randomUUID())

        assertThat(store.attachChallenge(stored.id, UUID.randomUUID())).isEqualTo(first)
        assertThat(store.find(stored.id)?.challengeId).isEqualTo(first)
    }

    @Test
    fun `an approval that has grown old is not sent any more`() {
        val id = initiate().then().statusCode(201).extract().path<String>("paymentId")
        change(
            "UPDATE payment_initiation SET state = 'APPROVED', " +
                "approved_at = clock_timestamp() - INTERVAL '61 minutes' WHERE id = '$id'",
        )

        status(id, "RJCT")
        assertThat(STATE).doesNotContainKey("rail.total")
    }

    private fun initiation(requestId: String) = Initiation(
        id = UUID.randomUUID(),
        tppId = FakeTppRegistryRestClient.AUTHORIZED_TPP,
        product = PaymentProduct.DOMESTIC_CZ,
        requestId = requestId,
        instruction = PaymentInstruction(DEBTOR, CREDITOR, "Synthetic Payee", "1000.00".toBigDecimal(), "CZK"),
        payer = Payer(UUID.randomUUID(), PaymentUpstreams.PARTY, "Synthetic Payer"),
    )

    private fun status(id: String, expected: String) {
        request().get("/v1/payments/domestic-cz/$id/status").then().statusCode(200)
            .body("transactionStatus", equalTo(expected))
    }

    private fun strings(query: String): List<String?> = dataSource.connection.use { connection ->
        val rows = connection.createStatement().executeQuery(query)
        buildList { while (rows.next()) add(rows.getString(1)) }
    }

    private fun change(statement: String) {
        dataSource.connection.use { it.createStatement().executeUpdate(statement) }
    }

    private fun initiate(
        requestId: String = "${UUID.randomUUID()}",
        body: String = order(),
        consent: String? = null,
    ): Response = given().apply { consent?.let { header("Consent-ID", it) } }
        .header("X-TPP-ID", FakeTppRegistryRestClient.AUTHORIZED_TPP).header("X-Request-ID", requestId)
        .contentType("application/json").body(body).post("/v1/payments/domestic-cz")

    private fun request(): RequestSpecification = given()
        .header("X-TPP-ID", FakeTppRegistryRestClient.AUTHORIZED_TPP).header("X-Request-ID", "${UUID.randomUUID()}")
}
