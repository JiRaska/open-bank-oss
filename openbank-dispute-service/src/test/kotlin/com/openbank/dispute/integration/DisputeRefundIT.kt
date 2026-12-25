// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.application.port.`in`.UpdateDisputeUseCase
import com.openbank.dispute.application.port.out.DisputeRepository
import com.openbank.dispute.application.port.out.RefundDeadlineRepository
import com.openbank.dispute.domain.model.CorrectClaimRequest
import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeRefund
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
    lateinit var deadlines: RefundDeadlineRepository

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
        review(id, "approve").statusCode(422).body("error", containsString("different person"))
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.AWAITING_APPROVAL)
        assertThat(requests(id)).isEmpty()
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `a second person approves and the request names both people, the amount and the deadline`() {
        val id = openAndResolve(RemediationOutcome.PARTIAL, BigDecimal("100.50"))
        review(id, "approve").statusCode(200)
            .body("refund.status", equalTo("REQUESTED"))
            .body("refund.approvedBy", equalTo("checker"))

        val event = requests(id).single()
        assertThat(event.path("disputeType").asText()).isEqualTo("UNAUTHORIZED")
        assertThat(event.path("outcome").asText()).isEqualTo("PARTIAL")
        assertThat(event.path("amount").decimalValue()).isEqualByComparingTo("100.50")
        assertThat(event.path("decidedBy").asText()).isEqualTo("maker")
        assertThat(event.path("approvedBy").asText()).isEqualTo("checker")
        assertThat(event.path("refundRevision").asInt()).isEqualTo(revision(id))
        assertThat(event.path("accountId").asText()).isEqualTo(load(id).accountId.toString())
        assertThat(event.path("refundDueDate").asText()).isEqualTo(load(id).refund?.dueDate.toString())

        review(id, "approve").statusCode(409)
        assertThat(requests(id)).hasSize(1)
    }

    @Test
    fun `approvals at the same time request one refund`() {
        repeat(ROUNDS) {
            val id = openAndResolve()
            val seen = revision(id)
            val results = together({ approve(id, "checker", seen) }, { approve(id, "other", seen) })
            assertThat(results.count { it.isSuccess }).isEqualTo(1)
            assertThat(requests(id)).hasSize(1)
        }
    }

    @Test
    fun `an approval and a change of the dispute at the same time never both apply`() {
        repeat(ROUNDS) {
            val id = openAndResolve()
            val seen = revision(id)
            val (approved, reopened) = together(
                { approve(id, "checker", seen) },
                { await { decisions.update(id, UpdateDisputeRequest(status = DisputeStatus.UNDER_REVIEW)) } },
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
            await { decisions.update(id, UpdateDisputeRequest(status = status)) }
            assertThat(load(id).refund?.decidedBy).`as`("$status").isNull()
            assertThatThrownBy { approve(id) }.`as`("$status")
                .isInstanceOf(IllegalStateException::class.java)
            assertThat(requests(id)).isEmpty()
        }
    }

    @Test
    fun `an undecided dispute can be withdrawn by the signed-in person, a decided one cannot`() {
        val undecided = open()
        given().contentType("application/json").queryParam("actor", "forged")
            .post("/api/v1/disputes/$undecided/withdraw").then().statusCode(200)
            .body("status", equalTo("WITHDRAWN"))
            .body("resolvedBy", equalTo("maker"))
            .body("refund.status", equalTo("NOT_DUE"))

        val decided = openAndResolve()
        post("$decided/withdraw").statusCode(409)
        approve(decided)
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
        approve(id)
        val transaction = UUID.randomUUID()
        val posted = RefundOutcome(id, 1, RefundStatus.POSTED, transaction, null)
        await { refunds.recordOutcome(posted) }
        await { refunds.recordOutcome(posted) }
        await { refunds.recordOutcome(RefundOutcome(id, 1, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")) }

        val refund = checkNotNull(load(id).refund)
        assertThat(refund.status).isEqualTo(RefundStatus.POSTED)
        assertThat(refund.refundTransactionId).isEqualTo(transaction)
        val steps = timelineTypes(id)
        assertThat(steps.count { it.startsWith("REFUND_POSTED") }).isEqualTo(1)
        assertThat(steps).noneMatch { it == "REFUND_REFUSED" }
    }

    @Test
    fun `a manual payment is recorded only when the booking service handed the refund over`() {
        val id = openAndResolve()
        manualPayment(id).statusCode(409)
        approve(id)
        // It may be booked at this very moment.
        manualPayment(id).statusCode(409)
        await { refunds.recordOutcome(RefundOutcome(id, 1, RefundStatus.MANUAL_DUE, null, "ACCOUNT_NOT_CREDITABLE")) }
        manualPayment(id, reference = " ").statusCode(422)
        review(id, "manual-payment/confirm").statusCode(409)
        manualPayment(id).statusCode(200).body("refund.status", equalTo("MANUAL_UNCONFIRMED"))

        // One person's word is not a payment: the claim stays open, late, and unreported.
        review(id, "manual-payment/confirm").statusCode(422).body("error", containsString("different person"))
        val due = checkNotNull(load(id).refund).dueDate
        assertThat(load(id).refund?.isOverdue(due.plusDays(1))).isTrue()
        assertThat(events(id, "dispute.refund_paid_manually")).isEmpty()

        manualPayment(id, reference = "PAY-2").statusCode(200)
        confirm(id, "checker")
        val paid = checkNotNull(load(id).refund)
        assertThat(paid.status).isEqualTo(RefundStatus.PAID_MANUALLY)
        assertThat(listOf(paid.manualReference, paid.manualRecordedBy, paid.manualConfirmedBy))
            .containsExactly("PAY-2", "maker", "checker")
        manualPayment(id).statusCode(409)
        val event = events(id, "dispute.refund_paid_manually").single()
        assertThat(event.path("amount").decimalValue()).isEqualByComparingTo("700.00")
        assertThat(event.path("currency").asText()).isEqualTo("CZK")
        assertThat(event.path("accountId").asText()).isEqualTo(load(id).accountId.toString())
        assertThat(event.path("refundRevision").asInt()).isEqualTo(paid.revision)
        assertThat(listOf("manualReference", "recordedBy", "confirmedBy").map { event.path(it).asText() })
            .containsExactly("PAY-2", "maker", "checker")
    }

    @Test
    fun `a handed-over refund decided for the merchant can be reopened, and only the new answer counts`() {
        val id = openAndResolve()
        approve(id)
        val own = RefundOutcome(id, 1, RefundStatus.MANUAL_DUE, null, DisputeRefund.OWN_ACCOUNT_TRANSFER)
        await { refunds.recordOutcome(own) }
        listOf(DisputeStatus.RESOLVED_MERCHANT, DisputeStatus.UNDER_REVIEW).forEach {
            await<Dispute> { decisions.update(id, UpdateDisputeRequest(status = it)) }
        }
        resolveOverHttp(id, "UPHELD").statusCode(200)
        approve(id)
        assertThat(requests(id).map { it.path("refundAttempt").asInt() }).containsExactlyInAnyOrder(1, 2)

        await { refunds.recordOutcome(own) }
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.REQUESTED)
        await { refunds.recordOutcome(own.copy(attempt = 2)) }
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.MANUAL_DUE)
        manualPayment(id).statusCode(200)
    }

    @Test
    fun `the database refuses a manual payment confirmed by the person who recorded it`() {
        val id = openAndResolve()
        val sql = "UPDATE disputes SET refund_status = 'PAID_MANUALLY', refund_manual_recorded_by = 'a', " +
            "refund_manual_confirmed_by = %s WHERE id = ?"
        listOf("'a'", "NULL").forEach { confirmed ->
            assertThatThrownBy { execute(sql.format(confirmed), id) }.`as`(confirmed)
                .hasMessageContaining("ck_disputes_manual_refund_two_people")
        }
        assertThat(execute(sql.format("'b'"), id)).isEqualTo(1)
    }

    @Test
    fun `a wrong amount is corrected on the same dispute and the deadline does not move`() {
        val id = openAndResolve()
        val reported = load(id)
        approve(id)
        await { refunds.recordOutcome(RefundOutcome(id, 1, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")) }

        correct(id, """{"amount":0,"currency":"CZK"}""").statusCode(422)
        correct(id, """{"amount":28.00,"currency":"euro"}""").statusCode(422)
        correct(id, """{"amount":28.00,"currency":"EUR","remediationAmount":28.00}""").statusCode(422)
        correct(id, """{"amount":28.00,"currency":"EUR"}""").statusCode(200)
            .body("refund.status", equalTo("AWAITING_APPROVAL"))
            .body("refund.decidedBy", equalTo("maker"))
            .body("refund.approvedBy", nullValue())
            .body("refund.reason", nullValue())

        val corrected = load(id)
        assertThat(corrected.amount).isEqualByComparingTo("28.00")
        assertThat(corrected.currency).isEqualTo("EUR")
        assertThat(corrected.filingDate).isEqualTo(reported.filingDate)
        assertThat(corrected.refund?.dueDate).isEqualTo(reported.refund?.dueDate)
        // The correction is a decision, so whoever made it cannot approve it.
        review(id, "approve").statusCode(422)
        approve(id)
        val sent = requests(id).associateBy { it.path("refundAttempt").asInt() }
        assertThat(sent.keys).containsExactlyInAnyOrder(1, 2)
        assertThat(sent.getValue(2).path("amount").decimalValue()).isEqualByComparingTo("28.00")
        assertThat(sent.getValue(2).path("currency").asText()).isEqualTo("EUR")
        correct(id, """{"amount":29.00,"currency":"EUR"}""").statusCode(409)

        // The first answer again, late: it says nothing about the second request.
        await { refunds.recordOutcome(RefundOutcome(id, 1, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")) }
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.REQUESTED)
        await { refunds.recordOutcome(RefundOutcome(id, 2, RefundStatus.POSTED, UUID.randomUUID(), null)) }
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.POSTED)
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `a claim corrected between review and approval is not approved`() {
        val id = openAndResolve()
        val seen = revision(id)
        await { refunds.correctClaim(id, CorrectClaimRequest(BigDecimal("900.00"), "CZK"), "second") }

        review(id, "approve", seen).statusCode(409)
        assertThat(requests(id)).isEmpty()
        // Neither person who changed the claim may approve it, not even its first decision-maker.
        listOf("maker", "second").forEach { person ->
            assertThatThrownBy { approve(id, person) }.`as`(person).isInstanceOf(IllegalArgumentException::class.java)
        }
        review(id, "approve").statusCode(200)
        assertThat(requests(id).single().path("amount").decimalValue()).isEqualByComparingTo("900.00")
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `a reference replaced before confirmation is not confirmed`() {
        val id = manualDue()
        await { refunds.recordManualPayment(id, "PAY-1", "maker") }
        val seen = revision(id)
        await { refunds.recordManualPayment(id, "PAY-2", "second") }

        review(id, "manual-payment/confirm", seen).statusCode(409)
        listOf("maker", "second").forEach { person ->
            assertThatThrownBy { confirm(id, person) }.`as`(person)
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(events(id, "dispute.refund_paid_manually")).isEmpty()
        review(id, "manual-payment/confirm").statusCode(200)
            .body("refund.status", equalTo("PAID_MANUALLY"))
            .body("refund.manualReference", equalTo("PAY-2"))
    }

    @Test
    fun `a change racing the second person never lets them confirm what they did not see`() {
        repeat(ROUNDS) {
            val claim = openAndResolve()
            val seenClaim = revision(claim)
            val correction = CorrectClaimRequest(BigDecimal("900.00"), "CZK")
            val (approved, corrected) = together(
                { approve(claim, "checker", seenClaim) },
                { await { refunds.correctClaim(claim, correction, "second") } },
            )
            assertThat(approved.isSuccess).isNotEqualTo(corrected.isSuccess)
            assertThat(requests(claim).map { it.path("amount").decimalValue().toInt() })
                .isEqualTo(if (approved.isSuccess) listOf(CLAIMED) else emptyList<Int>())

            val payment = manualDue()
            await { refunds.recordManualPayment(payment, "PAY-1", "maker") }
            val seenPayment = revision(payment)
            val (confirmed, replaced) = together(
                { confirm(payment, "checker", seenPayment) },
                { await { refunds.recordManualPayment(payment, "PAY-2", "second") } },
            )
            assertThat(confirmed.isSuccess).isNotEqualTo(replaced.isSuccess)
            assertThat(events(payment, "dispute.refund_paid_manually").map { it.path("manualReference").asText() })
                .isEqualTo(if (confirmed.isSuccess) listOf("PAY-1") else emptyList<String>())
        }
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `the second person must say what they reviewed`() {
        val id = openAndResolve()
        listOf("approve", "manual-payment/confirm").forEach { step ->
            post("$id/refund/$step").statusCode(400)
            given().contentType("application/json").body("{}").post("/api/v1/disputes/$id/refund/$step").then()
                .statusCode(400)
        }
        assertThat(requests(id)).isEmpty()
    }

    @Test
    fun `an undecided claim is corrected without deciding it`() {
        val id = open()
        correct(id, """{"amount":28.00,"currency":"EUR"}""").statusCode(200)
            .body("status", equalTo("OPEN"))
            .body("refund.status", equalTo("UNDECIDED"))
        assertThat(load(id).amount).isEqualByComparingTo("28.00")
    }

    @Test
    fun `disputes from before refunds existed are counted from their report date and can be paid`() {
        val undecided = open()
        val accepted = openAndResolve()
        val lateDay = LocalDate.of(2026, 6, 3)
        // Counted first: the scheduled job may start the missing refunds at any moment after the update.
        val before = await { deadlines.countOverdue(lateDay) }
        listOf(undecided, accepted).forEach {
            execute(
                "UPDATE disputes SET refund_status = NULL, refund_due_date = NULL, refund_decided_by = NULL, " +
                    "filing_date = DATE '2026-06-01' WHERE id = ?",
                it,
            )
        }

        while (await { deadlines.startMissing(1) } > 0) Unit

        assertThat(await { deadlines.countOverdue(lateDay) }).isEqualTo(before + 2)
        val refund = checkNotNull(load(accepted).refund)
        assertThat(refund.dueDate).isEqualTo("2026-06-02")
        assertThat(refund.status).isEqualTo(RefundStatus.REFUSED)
        assertThat(refund.reason).isEqualTo(DisputeRefund.DECIDED_BEFORE_REFUNDS)
        assertThat(load(undecided).refund?.status).isEqualTo(RefundStatus.UNDECIDED)

        correct(accepted, """{"amount":700.00,"currency":"CZK"}""").statusCode(200)
        approve(accepted)
        assertThat(requests(accepted).last().path("refundDueDate").asText()).isEqualTo("2026-06-02")
    }

    @Test
    fun `the customer's list names no staff and gives no internal reason`() {
        val id = openAndResolve()
        approve(id)
        await { refunds.recordOutcome(RefundOutcome(id, 1, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")) }
        val body = given().get("/api/v1/disputes/account/${load(id).accountId}").then().statusCode(200)
            .body("[0].id", equalTo(id.toString()))
            .body("[0].refund.status", equalTo("IN_PROGRESS"))
            .extract().asString()
        assertThat(body).doesNotContain("maker", "checker", "AMOUNT_MISMATCH", "resolvedBy", "decidedBy", "reason")
        // Staff still see all of it.
        given().get("/api/v1/disputes/$id").then().statusCode(200).body("refund.reason", equalTo("AMOUNT_MISMATCH"))
    }

    @Test
    fun `a refused refund stays owed until the claim is decided for the merchant`() {
        val id = openAndResolve()
        approve(id)
        await { refunds.recordOutcome(RefundOutcome(id, 1, RefundStatus.REFUSED, null, "AMOUNT_MISMATCH")) }
        manualPayment(id).statusCode(409)
        await { decisions.update(id, UpdateDisputeRequest(status = DisputeStatus.RESOLVED_MERCHANT)) }
        assertThat(load(id).refund?.status).isEqualTo(RefundStatus.NOT_DUE)
    }

    @Test
    fun `overdue refunds are counted from the database`() {
        val id = open()
        val due = checkNotNull(load(id).refund).dueDate
        val dueThatDay = await { deadlines.countDueOn(due) }
        val onTheDay = await { deadlines.countOverdue(due) }
        assertThat(dueThatDay).isGreaterThan(0)
        assertThat(await { deadlines.countOverdue(due.plusDays(1)) }).isEqualTo(onTheDay + dueThatDay)
        assertThat(await { deadlines.countOverdue(LocalDate.of(2000, 1, 1)) }).isZero()
        await { decisions.withdraw(id, "maker") }
        assertThat(await { deadlines.countDueOn(due) }).isEqualTo(dueThatDay - 1)
    }

    @Test
    fun `other disputes have no refund and are requested without a second person, as before`() {
        val id = open(type = "DUPLICATE")
        resolveOverHttp(id, "UPHELD").statusCode(200).body("refund", nullValue())
        assertThat(requests(id).single().path("disputeType").asText()).isEqualTo("DUPLICATE")
        review(id, "approve", 0).statusCode(409)
    }

    @Test
    @TestSecurity(user = "reader", roles = ["ROLE_VIEWER", "ROLE_AUDITOR", "ROLE_API"])
    fun `a reader or a machine role cannot take a refund decision`() {
        val id = UUID.randomUUID()
        review(id, "approve", 1).statusCode(403)
        manualPayment(id).statusCode(403)
        review(id, "manual-payment/confirm", 1).statusCode(403)
        correct(id, """{"amount":1.00,"currency":"CZK"}""").statusCode(403)
    }

    @Test
    fun `an unknown dispute is not found`() {
        review(UUID.randomUUID(), "approve", 1).statusCode(404)
    }

    private fun open(type: String = "UNAUTHORIZED"): UUID = given().contentType("application/json").body(
        """{"transactionId":"${UUID.randomUUID()}","accountId":"${UUID.randomUUID()}",""" +
            """"partyId":"${UUID.randomUUID()}","disputeType":"$type","amount":700.00,"currency":"CZK",""" +
            """"description":"I did not make this payment","transactionDate":"2026-12-01"}""",
    ).post("/api/v1/disputes").then().statusCode(201).extract().jsonPath().getUUID("id")
        // The reference is the opening millisecond and unique, so the next dispute must wait for its own.
        .also { Thread.sleep(2) }

    private fun manualDue(): UUID = openAndResolve().also { id ->
        approve(id)
        val handedOver = RefundOutcome(id, 1, RefundStatus.MANUAL_DUE, null, "AUTOMATIC_REFUND_OFF")
        await<Dispute?> { refunds.recordOutcome(handedOver) }
    }

    private fun openAndResolve(
        outcome: RemediationOutcome = RemediationOutcome.UPHELD,
        amount: BigDecimal? = null,
    ): UUID = open().also { id ->
        await<Dispute> {
            decisions.resolve(
                id,
                ResolveDisputeRequest(outcome = outcome, remediationAmount = amount, resolvedBy = "maker"),
                "maker",
            )
        }
    }

    private fun resolveOverHttp(id: UUID, outcome: String, resolvedBy: String = "maker"): ValidatableResponse = given()
        .contentType("application/json")
        .body("""{"outcome":"$outcome","resolvedBy":"$resolvedBy"}""")
        .post("/api/v1/disputes/$id/resolve").then()

    private fun post(path: String): ValidatableResponse =
        given().contentType("application/json").post("/api/v1/disputes/$path").then()

    /** The second person's step, by default on exactly what is stored now. */
    private fun review(id: UUID, step: String, revision: Int = revision(id)): ValidatableResponse = given()
        .contentType("application/json")
        .body("""{"revision":$revision}""")
        .post("/api/v1/disputes/$id/refund/$step").then()

    private fun revision(id: UUID): Int = checkNotNull(load(id).refund).revision

    private fun approve(id: UUID, person: String = "checker", revision: Int = revision(id)): Dispute? =
        await { refunds.approve(id, revision, person) }

    private fun confirm(id: UUID, person: String, revision: Int = revision(id)): Dispute? =
        await { refunds.confirmManualPayment(id, revision, person) }

    private fun manualPayment(id: UUID, reference: String = "PAY-1"): ValidatableResponse = given()
        .contentType("application/json")
        .body("""{"reference":"$reference"}""")
        .post("/api/v1/disputes/$id/refund/manual-payment").then()

    private fun correct(id: UUID, body: String): ValidatableResponse = given().contentType("application/json")
        .body(body).post("/api/v1/disputes/$id/refund/correct").then()

    private fun execute(sql: String, id: UUID): Int = dataSource.connection.use { db ->
        db.prepareStatement(sql).use {
            it.setObject(1, id)
            it.executeUpdate()
        }
    }

    private fun load(id: UUID): Dispute = checkNotNull(await { disputes.findById(id) })

    private fun requests(id: UUID): List<JsonNode> = events(id, "dispute.remediation_requested")

    private fun events(id: UUID, type: String): List<JsonNode> =
        rows("SELECT payload FROM dispute_outbox WHERE aggregate_id = ? AND event_type = '$type'", id)
            .map(mapper::readTree)

    private fun timelineTypes(id: UUID): List<String> =
        rows("SELECT event_type FROM dispute_timeline WHERE dispute_id = ?", id)

    private fun rows(sql: String, id: UUID): List<String> = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { generateSequence { if (it.next()) it.getString(1) else null }.toList() }
        }
    }

    /** [call] runs inside: the repositories need the Vert.x context when they are called, not only later. */
    private fun <T> await(call: () -> Uni<T>): T = VertxContextSupport.subscribeAndAwait { call() }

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

        /** The amount [open] claims. */
        const val CLAIMED = 700
    }
}
