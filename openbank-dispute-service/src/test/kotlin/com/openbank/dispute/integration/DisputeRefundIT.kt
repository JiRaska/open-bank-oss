// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.application.port.`in`.UpdateDisputeUseCase
import com.openbank.dispute.application.port.out.DisputeRepository
import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.RefundOutcome
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.dispute.domain.model.RemediationOutcome
import com.openbank.dispute.domain.model.ResolveDisputeRequest
import com.openbank.dispute.domain.model.UpdateDisputeRequest
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.response.ValidatableResponse
import io.smallrye.mutiny.Uni
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource

/**
 * The refund decision over real HTTP and real PostgreSQL (#15759): who may take which step, from
 * which state, and that two people racing each other leave one request behind.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(DisputeIntegrationAuthzOffProfile::class)
@TestSecurity(user = "maker", roles = ["ROLE_OPERATOR"])
class DisputeRefundIT {
    @Inject
    lateinit var disputes: DisputeRepository

    @Inject
    lateinit var decisions: UpdateDisputeUseCase

    @Inject
    lateinit var refunds: RefundUseCase

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var mapper: ObjectMapper

    @Test
    fun `accepting a claim asks for a second person and requests nothing yet`() {
        val id = open()
        resolveOverHttp(id, "UPHELD").statusCode(200)
            .body("refund.status", equalTo("AWAITING_APPROVAL"))
            .body("refund.decidedBy", equalTo("maker"))
        assertThat(requests(id)).isEmpty()
    }

    @Test
    fun `the person who decided cannot approve, whatever name the request body carried`() {
        val id = open()
        // resolvedBy is client text; the signed-in person is what counts.
        resolveOverHttp(id, "UPHELD", resolvedBy = "somebody else").statusCode(200)
        post("$id/refund/approve").statusCode(422).body("error", containsString("different person"))
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.AWAITING_APPROVAL)
        assertThat(requests(id)).isEmpty()
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `a second person approves and the request names both people, the amount and the deadline`() {
        val id = openAndResolve(RemediationOutcome.PARTIAL, BigDecimal("100.50"))
        post("$id/refund/approve").statusCode(200)
            .body("refund.status", equalTo("REQUESTED"))
            .body("refund.approvedBy", equalTo("checker"))

        val event = requests(id).single()
        assertThat(event.path("disputeType").asText()).isEqualTo("UNAUTHORIZED")
        assertThat(event.path("outcome").asText()).isEqualTo("PARTIAL")
        assertThat(event.path("amount").decimalValue()).isEqualByComparingTo("100.50")
        assertThat(event.path("decidedBy").asText()).isEqualTo("maker")
        assertThat(event.path("approvedBy").asText()).isEqualTo("checker")
        assertThat(event.path("refundDueDate").asText()).isEqualTo(load(id).refund?.dueDate.toString())

        post("$id/refund/approve").statusCode(409)
        assertThat(requests(id)).hasSize(1)
    }

    @Test
    fun `approvals at the same time request one refund`() {
        repeat(ROUNDS) {
            val id = openAndResolve()
            val results = together({ await(refunds.approve(id, "checker")) }, { await(refunds.approve(id, "other")) })
            assertThat(results.count { it.isSuccess }).isEqualTo(1)
            assertThat(requests(id)).hasSize(1)
        }
    }

    @Test
    fun `an approval and a change of the dispute at the same time never both apply`() {
        repeat(ROUNDS) {
            val id = openAndResolve()
            val (approved, reopened) = together(
                { await(refunds.approve(id, "checker")) },
                { await(decisions.update(id, UpdateDisputeRequest(status = DisputeStatus.UNDER_REVIEW))) },
            )
            assertThat(approved.isSuccess).isNotEqualTo(reopened.isSuccess)
            val expected = if (approved.isSuccess) RefundStatus.REQUESTED else RefundStatus.UNDECIDED
            assertThat(load(id).refund?.status).isEqualTo(expected)
            assertThat(requests(id)).hasSize(if (approved.isSuccess) 1 else 0)
        }
    }

    @Test
    fun `reopening, escalating and deciding for the merchant take the decision back`() {
        listOf(DisputeStatus.UNDER_REVIEW, DisputeStatus.ESCALATED, DisputeStatus.RESOLVED_MERCHANT).forEach { status ->
            val id = openAndResolve()
            await(decisions.update(id, UpdateDisputeRequest(status = status)))
            assertThat(load(id).refund?.decidedBy).`as`("$status").isNull()
            assertThatThrownBy { await(refunds.approve(id, "checker")) }.`as`("$status")
                .isInstanceOf(IllegalStateException::class.java)
            assertThat(requests(id)).isEmpty()
        }
    }

    @Test
    fun `an undecided dispute can be withdrawn by the signed-in person, a decided one cannot`() {
        val undecided = open()
        given().queryParam("actor", "forged").post("/api/v1/disputes/$undecided/withdraw").then().statusCode(200)
            .body("status", equalTo("WITHDRAWN"))
            .body("resolvedBy", equalTo("maker"))
            .body("refund.status", equalTo("NOT_DUE"))

        val decided = openAndResolve()
        post("$decided/withdraw").statusCode(409)
        await(refunds.approve(decided, "checker"))
        post("$decided/withdraw").statusCode(409)
        post("$decided/escalate").statusCode(409)
        assertThat(load(decided).refund?.status).isEqualTo(RefundStatus.REQUESTED)
    }

    @Test
    fun `a claim cannot be accepted by a plain status change`() {
        val id = open()
        given().contentType("application/json").body("""{"status":"RESOLVED_CUSTOMER"}""")
            .put("/api/v1/disputes/$id").then().statusCode(409)
        assertThat(load(id).status).isEqualTo(DisputeStatus.OPEN)
    }

    @Test
    fun `the booking outcome is recorded once and a repeated or late one changes nothing`() {
        val id = openAndResolve()
        await(refunds.approve(id, "checker"))
        val transaction = UUID.randomUUID()
        val posted = RefundOutcome(id, RefundStatus.POSTED, transaction, null)
        await(refunds.recordOutcome(posted))
        await(refunds.recordOutcome(posted))
        await(refunds.recordOutcome(RefundOutcome(id, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")))

        val refund = checkNotNull(load(id).refund)
        assertThat(refund.status).isEqualTo(RefundStatus.POSTED)
        assertThat(refund.refundTransactionId).isEqualTo(transaction)
        val steps = await(disputes.findById(id).flatMap { timelineTypes(id) })
        assertThat(steps.count { it.startsWith("REFUND_POSTED") }).isEqualTo(1)
        assertThat(steps).noneMatch { it == "REFUND_REFUSED" }
    }

    @Test
    fun `a manual payment is recorded only when the booking service handed the refund over`() {
        val id = openAndResolve()
        manualPayment(id).statusCode(409)
        await(refunds.approve(id, "checker"))
        // It may be booked at this very moment.
        manualPayment(id).statusCode(409)
        await(refunds.recordOutcome(RefundOutcome(id, RefundStatus.MANUAL_DUE, null, "ACCOUNT_NOT_CREDITABLE")))
        manualPayment(id, reference = " ").statusCode(422)
        manualPayment(id).statusCode(200).body("refund.status", equalTo("PAID_MANUALLY"))
        manualPayment(id).statusCode(409)
        assertThat(events(id, "dispute.refund_paid_manually")).hasSize(1)
    }

    @Test
    fun `a refused refund stays owed until the claim is decided for the merchant`() {
        val id = openAndResolve()
        await(refunds.approve(id, "checker"))
        await(refunds.recordOutcome(RefundOutcome(id, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")))
        manualPayment(id).statusCode(409)
        await(decisions.update(id, UpdateDisputeRequest(status = DisputeStatus.RESOLVED_MERCHANT)))
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.NOT_DUE)
    }

    @Test
    fun `overdue refunds are counted from the database`() {
        val id = open()
        val due = checkNotNull(load(id).refund).dueDate
        val onTheDay = await(disputes.countOverdueRefunds(due))
        assertThat(await(disputes.countOverdueRefunds(due.plusDays(1)))).isGreaterThan(onTheDay)
        assertThat(await(disputes.countOverdueRefunds(LocalDate.of(2000, 1, 1)))).isZero()
    }

    @Test
    fun `other disputes have no refund and are requested without a second person, as before`() {
        val id = open(type = "DUPLICATE")
        resolveOverHttp(id, "UPHELD").statusCode(200).body("refund", nullValue())
        assertThat(requests(id).single().path("disputeType").asText()).isEqualTo("DUPLICATE")
        post("$id/refund/approve").statusCode(409)
    }

    @Test
    @TestSecurity(user = "reader", roles = ["ROLE_VIEWER", "ROLE_AUDITOR", "ROLE_API"])
    fun `a reader or a machine role cannot take a refund decision`() {
        val id = UUID.randomUUID()
        post("$id/refund/approve").statusCode(403)
        manualPayment(id).statusCode(403)
    }

    @Test
    fun `an unknown dispute is not found`() {
        post("${UUID.randomUUID()}/refund/approve").statusCode(404)
    }

    private fun open(type: String = "UNAUTHORIZED"): UUID = given().contentType("application/json").body(
        """{"transactionId":"${UUID.randomUUID()}","accountId":"${UUID.randomUUID()}",""" +
            """"partyId":"${UUID.randomUUID()}","disputeType":"$type","amount":700.00,"currency":"CZK",""" +
            """"description":"I did not make this payment","transactionDate":"2026-12-01"}""",
    ).post("/api/v1/disputes").then().statusCode(201).extract().jsonPath().getUUID("id")
        // The reference is the opening millisecond and unique, so the next dispute must wait for its own.
        .also { Thread.sleep(2) }

    private fun openAndResolve(
        outcome: RemediationOutcome = RemediationOutcome.UPHELD,
        amount: BigDecimal? = null,
    ): UUID = open().also { id ->
        await(
            decisions.resolve(
                id,
                ResolveDisputeRequest(outcome = outcome, remediationAmount = amount, resolvedBy = "maker"),
                "maker",
            ),
        )
    }

    private fun resolveOverHttp(id: UUID, outcome: String, resolvedBy: String = "maker"): ValidatableResponse = given()
        .contentType("application/json")
        .body("""{"outcome":"$outcome","resolvedBy":"$resolvedBy"}""")
        .post("/api/v1/disputes/$id/resolve").then()

    private fun post(path: String): ValidatableResponse =
        given().contentType("application/json").post("/api/v1/disputes/$path").then()

    private fun manualPayment(id: UUID, reference: String = "PAY-1"): ValidatableResponse = given()
        .contentType("application/json")
        .body("""{"reference":"$reference"}""")
        .post("/api/v1/disputes/$id/refund/manual-payment").then()

    private fun load(id: UUID): Dispute = checkNotNull(await(disputes.findById(id)))

    private fun requests(id: UUID): List<JsonNode> = events(id, "dispute.remediation_requested")

    private fun events(id: UUID, type: String): List<JsonNode> =
        rows("SELECT payload FROM dispute_outbox WHERE aggregate_id = ? AND event_type = '$type'", id)
            .map(mapper::readTree)

    private fun timelineTypes(id: UUID): Uni<List<String>> =
        Uni.createFrom().item { rows("SELECT event_type FROM dispute_timeline WHERE dispute_id = ?", id) }

    private fun rows(sql: String, id: UUID): List<String> = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { generateSequence { if (it.next()) it.getString(1) else null }.toList() }
        }
    }

    private fun <T> await(uni: Uni<T>): T = VertxContextSupport.subscribeAndAwait { uni }

    private fun <T> together(vararg calls: () -> T): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(calls.size)
        return try {
            pool.invokeAll(calls.map { call -> Callable { runCatching { call() } } }).map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    private companion object {
        const val ROUNDS = 5
    }
}
