// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.domestic.infrastructure.approval.PostgresApprovalStore
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.Response
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

/**
 * Proves the approval-claim reconciliation RUNS when the scheduler dispatches it: it publishes the
 * findings of the shipped read-only query as a gauge and records workflow liveness on every run —
 * against the postgres approval-store build variant, on real Postgres.
 *
 * It drives the real cron instead of calling `reconcile()`: a direct call supplies the Vert.x
 * context the real scheduler does not (#2148, #2187). And a gauge reading zero is never asserted
 * alone — it is indistinguishable from a job that never ran, so every clean read is paired with
 * `openbank.workflow.success.recorded` (KQ-20/23).
 *
 * The query's own five-minute recency window keeps the in-flight fixtures of the clean cases
 * invisible to any racing tick; only the backdated claim of the finding case is ever reportable.
 */
@QuarkusTest
@TestProfile(ApprovalReconciliationSchedulerIT.FastReconciliationProfile::class)
class ApprovalReconciliationSchedulerIT {

    /** Literals only: a QuarkusTestProfile loads in a different classloader from the test. */
    class FastReconciliationProfile : QuarkusTestProfile {
        // Resources of other domestic tests are global, and one of them switches the outbox
        // dispatcher off. That would leave the dispatched status changes unpublished.
        override fun disableGlobalTestResources(): Boolean = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(DomesticPaymentBootSmokeIT.InMemoryKafkaResource::class.java),
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedisTestResource::class.java,
                mapOf("db" to "openbank_domestic_payment_it"),
            ),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.approval.store" to "postgres",
            "authz.enforce" to "true",
            "authz.four-eyes.enforce" to "true",
            "openbank.outbox.dispatch-enabled" to "true",
            "openbank.outbox.poll-interval" to "1s",
            "quarkus.scheduler.enabled" to "true",
            "openbank.domestic.approval-reconciliation.cron" to "*/2 * * * * ?",
        )

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(StatusTransitionFourEyesPdp::class.java)
    }

    /**
     * Allows everything and flags only the status transition, as `rules.yaml: four_eyes.verbs`
     * does. Flagging more would also pause payment creation and the checker's own decision.
     */
    @Alternative
    @ApplicationScoped
    class StatusTransitionFourEyesPdp : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery) =
            AuthzDecision(allow = true, attributes = mapOf("four_eyes_required" to (query.action == GATED_ACTION)))
    }

    @Inject
    lateinit var store: ApprovalStore

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var meterRegistry: MeterRegistry

    @BeforeEach
    fun `start from an empty postgres store`() {
        assertThat(store).isInstanceOf(PostgresApprovalStore::class.java)
        update("DELETE FROM domestic_operator_approvals")
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `a scheduler-dispatched run reports the claim that had no status change`() {
        val payment = createPayment()
        val orphan = approvedTransition(payment, "CANCELLED")
        // What a crash between the two transactions leaves behind: the claim is committed, the
        // handler never ran.
        assertThat(claim(orphan)?.status).isEqualTo(ApprovalStatus.EXECUTED)
        assertThat(paymentStatus(payment)).isEqualTo("RECEIVED")

        // One transaction: no scheduler tick may see only part of this fixture.
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.backdate(CLAIM_BACKDATE_SQL, UUID.fromString(orphan))
            connection.backdate(OUTBOX_BACKDATE_SQL, payment)
            connection.commit()
        }

        assertThat(await { findings() == 1.0 && successRecorded() == 1.0 })
            .describedAs(
                "a scheduler-dispatched run must count the unreconciled claim and record its success — " +
                    "neither moving means the tick never ran or threw off the Vert.x context " +
                    "(gauge=%s, success=%s)",
                findings(),
                successRecorded(),
            )
            .isTrue()
        assertThat(findings()).isEqualTo(1.0)
        assertThat(successRecorded()).isEqualTo(1.0)
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `a healthy executed claim leaves the gauge at zero on a demonstrable run`() {
        val payment = createPayment()
        val healthy = approvedTransition(payment, "VALIDATED")
        assertThat(transition(payment, "VALIDATED", healthy).statusCode).isEqualTo(200)
        // The evidence the query reads: the status change names the approval it spent.
        assertThat(consumedApprovals(payment)).containsExactly(healthy)

        // A gauge at 0 alone is vacuous (KQ-20/23): await it paired with the run-happened flag.
        // After a preceding finding case the zero is reachable only by a run that saw the
        // cleaned-up store.
        assertThat(await { successRecorded() == 1.0 && findings() == 0.0 })
            .describedAs(
                "a run must demonstrably happen and report no finding for a healthy claim " +
                    "(gauge=%s, success=%s)",
                findings(),
                successRecorded(),
            )
            .isTrue()

        // Let further ticks see the finished fixture before the final read.
        Thread.sleep(SETTLE_MILLIS)
        assertThat(findings()).describedAs("the healthy claim is never reported").isEqualTo(0.0)
        assertThat(successRecorded()).isEqualTo(1.0)
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `a claim inside the recency window may still be running and is not reported`() {
        val payment = createPayment()
        val recent = approvedTransition(payment, "CANCELLED")
        // Claimed without an effect but NOT backdated: the shipped query leaves claims younger
        // than five minutes out because their handler may still be running. The scheduler must
        // publish that verdict, not one of its own.
        assertThat(claim(recent)?.status).isEqualTo(ApprovalStatus.EXECUTED)

        assertThat(await { successRecorded() == 1.0 && findings() == 0.0 })
            .describedAs(
                "a run must demonstrably happen and report no finding for a recent claim " +
                    "(gauge=%s, success=%s)",
                findings(),
                successRecorded(),
            )
            .isTrue()

        Thread.sleep(SETTLE_MILLIS)
        assertThat(findings()).describedAs("a claim younger than five minutes is not reported").isEqualTo(0.0)
        assertThat(successRecorded()).isEqualTo(1.0)
    }

    // --- fixture -----------------------------------------------------------------------------

    private fun createPayment(): UUID = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", "reconciliation-scheduler-it-${UUID.randomUUID()}")
        .body(
            """
            {
              "debtorAccountId": "${UUID.randomUUID()}",
              "debtorAccountNumber": "1234567899",
              "debtorBankCode": "0800",
              "debtorName": "Alice Example",
              "creditorAccountNumber": "9876543211",
              "creditorBankCode": "0100",
              "creditorName": "Brno Utility",
              "amount": 40.00,
              "currency": "CZK",
              "priority": "STANDARD",
              "endToEndId": "E2E-RECONCILIATION-IT"
            }
            """.trimIndent(),
        )
        .post("/api/v1/domestic-payments")
        .then().statusCode(201).extract()
        .let { UUID.fromString(it.jsonPath().getString("id")) }

    private fun transition(payment: UUID, target: String, approval: String? = null): Response = RestAssured.given()
        .contentType("application/json")
        .apply { approval?.let { header("X-Approval-Id", it) } }
        .body("""{"targetStatus":"$target"}""")
        .patch("/api/v1/domestic-payments/$payment/status")

    /** The maker's paused request, approved by another operator and ready to be retried. */
    private fun approvedTransition(payment: UUID, target: String): String {
        val paused = transition(payment, target)
        assertThat(paused.statusCode).isEqualTo(PAUSED)
        return paused.jsonPath().getString("approvalId").also(::approveTransition)
    }

    private fun approveTransition(id: String) {
        val approved = runOnSafeVertxContext { store.decideByPerson(id, CHECKER, "person-checker", true) }
        assertThat(approved?.status).isEqualTo(ApprovalStatus.APPROVED)
    }

    private fun claim(id: String) = runOnSafeVertxContext { store.markExecuted(id) }

    /** The findings gauge; null when nothing is registered under the name. */
    private fun findings(): Double? = meterRegistry.find(FINDINGS_GAUGE).gauge()?.value()

    /** The run-happened flag (0/1) beside the liveness age gauge, queried by its shared name. */
    private fun successRecorded(): Double? = meterRegistry
        .find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW)
        .gauge()
        ?.value()

    /** The approval recorded with each status change of [payment], oldest first. */
    private fun consumedApprovals(payment: UUID): List<String?> = dataSource.connection.use { connection ->
        connection.readRows(CONSUMED_APPROVALS_SQL, payment, STATUS_CHANGED) { it.getString(1) }
    }

    private fun paymentStatus(payment: UUID): String? = dataSource.connection.use { connection ->
        connection.readRows(PAYMENT_STATUS_SQL, payment) { it.getString(1) }.firstOrNull()
    }

    private fun <T> Connection.readRows(sql: String, vararg arguments: Any, read: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rows ->
                generateSequence { if (rows.next()) rows else null }.map(read).toList()
            }
        }

    private fun Connection.backdate(sql: String, id: Any) {
        prepareStatement(sql).use { statement ->
            statement.setString(1, BACKDATE)
            statement.setObject(2, id)
            statement.executeUpdate()
        }
    }

    private fun update(sql: String, vararg arguments: Any): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }

    private fun await(ready: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + BUDGET_NANOS
        while (System.nanoTime() < deadline) {
            if (ready()) return true
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
        return ready()
    }

    private companion object {
        const val GATED_ACTION = "domestic-payment.transitionStatus"
        const val STATUS_CHANGED = "domestic.payment.status-changed"
        const val MAKER = "00000000-0000-0000-0000-000000000099"
        const val CHECKER = "00000000-0000-0000-0000-000000000098"

        // Spelled as literals on purpose: these are the two names the alerts read, so a drift on
        // either side fails here rather than silently un-wiring the alarm. The liveness gauges are
        // queried through WorkflowLivenessMetrics, the shared truth for THEIR names.
        const val FINDINGS_GAUGE = "openbank.domestic.approval.unreconciled.claims"
        const val WORKFLOW = "domestic-approval-reconciliation"

        const val PAUSED = 202
        const val BACKDATE = "10 minutes"
        const val CLAIM_BACKDATE_SQL =
            "UPDATE domestic_operator_approvals SET claimed_at = claimed_at - ?::interval WHERE id = ?"
        const val OUTBOX_BACKDATE_SQL =
            "UPDATE domestic_payment_outbox SET created_at = created_at - ?::interval WHERE aggregate_id = ?"
        const val CONSUMED_APPROVALS_SQL =
            "SELECT consumed_approval_id FROM domestic_payment_outbox " +
                "WHERE aggregate_id = ? AND event_type = ? ORDER BY id"
        const val PAYMENT_STATUS_SQL = "SELECT status FROM domestic_payments WHERE payment_id = ?"
        const val BUDGET_NANOS = 60_000_000_000L
        const val POLL_INTERVAL_MILLIS = 250L
        const val SETTLE_MILLIS = 5_000L
    }
}
