// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.transaction.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * The #15748 acceptance for `transaction.reverse`, over real HTTP: a human maker parks at 202,
 * a DIFFERENT operator releases it through the service's own checker endpoint, the byte-identical
 * retry executes exactly once, and the exempted M2M caller (sepa-payment's R-transaction return)
 * never parks at all — the `rules.yaml four_eyes.exemptions` entry proven at the HTTP layer, not
 * only in rego.
 *
 * Shape mirrors [MergeSweepApprovalBindingIT] (same module, same PDP-substitution reasoning) and
 * `SettlementFourEyesFlowIT` / `ScaFourEyesFlowIT` (the four-eyes flow assertions themselves):
 * ordered steps with per-step `@TestSecurity`, because maker ≠ checker is enforced by
 * `ApprovalStore.decide` itself, so one identity could never walk the whole flow. Real HTTP — not
 * mocked repositories — is the point: the 202, the X-Approval-Id consumption, the fingerprint
 * binding and the 403/409 statuses all live in `AuthorizeInterceptor` + `RedisApprovalStore`
 * behind the JAX-RS layer.
 *
 * Statuses verified against the shipping code, NOT guessed:
 * - self-approval → **403**: libs-runtime `SelfApprovalNotAllowedMapper` (ADR-0155) is the only
 *   registered mapper for `SelfApprovalNotAllowedException` — the settlement and sca flow ITs
 *   assert 403 too. (The plan's "422" wording is the generic `IllegalStateException` mapping and
 *   does not apply: the exception has its own dedicated mapper.)
 * - re-deciding an already-decided approval via PATCH → **409** (`InvalidApprovalStateMapper`,
 *   the Redis `STATE` branch of `decide`) — settlement step 7.
 * - retry of a CONSUMED approval at the flagged endpoint → a **fresh 202 with a new approvalId**
 *   (the interceptor cannot satisfy an EXECUTED approval, so it re-parks; the execution it was
 *   consumed for does not repeat) — settlement step 9, sca step 8.
 * - tampered body → **fresh 202 with a new approvalId** (request fingerprint mismatch, #4754) and,
 *   like step 3 of [MergeSweepApprovalBindingIT], this is the negative that makes "executes exactly
 *   once" mean something: a gate that paused everything would also pass by pausing these.
 *
 * The deployed-policy truth (which actions OPA flags, and that sepa-payment's reversal is exempt
 * while a ROLE_OPERATOR human is still flagged) is measured with `opa eval` against the generated
 * bundle ConfigMaps — #15748 PR-1 Task 1's eval matrix, cases T1/T2/T4/T9. This IT proves the
 * service CONSUMES such decisions correctly end to end.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@TestProfile(TransactionReverseFourEyesFlowIT.FourEyesProfile::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class TransactionReverseFourEyesFlowIT {

    /**
     * Stands in for the OPA sidecar exactly like [MergeSweepApprovalBindingIT.AlwaysFourEyesPdp]:
     * allows everything and flags ONLY `transaction.reverse` — and not the exempted
     * `service-account-openbank-sepa-payment` — mirroring `rules.yaml four_eyes` (verbs: `reverse`
     * for the money-path scope; the new exemption entry `transaction.reverse:
     * [service-account-openbank-sepa-payment]`) as committed for #15748. Keyed on `action` +
     * `principal.id` only, because that is exactly what `rest.rego`'s `four_eyes_exempt` keys on
     * (`input.principal.id in data.rules.four_eyes.exemptions[input.action]`) — never a role, never
     * `principal.type` (AZ-02).
     *
     * Scoping is load-bearing: flagging `transaction.approval.decide` would make the checker's
     * PATCH park its own approval (circular four-eyes) and the flow would stall at 202 —
     * `rules.yaml four_eyes.verbs` does not list `decide`, and the Task 1 rego suite pins that
     * circularity. The real sidecar is unreachable in a test and a swallowed PDP failure would
     * leave the gate untested, which is why the [FourEyesProfile] swaps it via a CDI alternative.
     */
    @Alternative
    @Priority(1)
    @ApplicationScoped
    class FourEyesReversePdp : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision = AuthzDecision(
            allow = true,
            attributes = mapOf(
                "four_eyes_required" to
                    (query.action in FLAGGED_ACTIONS && query.principal.id !in EXEMPT_M2M_CALLERS),
            ),
        )

        companion object {
            /** The actions this test exercises that the deployed bundle flags for a human caller. */
            private val FLAGGED_ACTIONS = setOf("transaction.reverse")

            /** Mirrors `rules.yaml four_eyes.exemptions["transaction.reverse"]` (sepa-payment only —
             *  the shared `openbank-services` client deliberately STAYS flagged, eval case T9). */
            private val EXEMPT_M2M_CALLERS = setOf("service-account-openbank-sepa-payment")
        }
    }

    class FourEyesProfile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "authz.enforce" to "true",
            "authz.four-eyes.enforce" to "true",
            // Same two guards MergeSweepApprovalBindingIT records as load-bearing for this module:
            // the DB-touching @Scheduled beans (StuckSagaGauge, outbox gauge + dispatcher) starve
            // the reactive pool mid-flow, and a workflow start on the executed retry has no Temporal
            // server in a @QuarkusTest. Both scoped to THIS profile, never to the module.
            "quarkus.scheduler.enabled" to "false",
            "openbank.transaction.worker.enabled" to "false",
        )

        override fun getEnabledAlternatives() = setOf<Class<*>>(FourEyesReversePdp::class.java)
    }

    @Inject
    lateinit var dataSource: DataSource

    /**
     * Step 1 seeds two COMPLETED debits, both reversed later: A goes through the human maker/
     * checker journey, B is the machine-control target. `transaction.create` is not a four-eyes
     * verb, so seeding must NOT park — a 201 here is already one control.
     */
    @Test
    @Order(1)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `seeding a plain transaction.create is not parked`() {
        originalA = createDebit("four-eyes-rev-a-${UUID.randomUUID()}")
        originalB = createDebit("four-eyes-rev-b-${UUID.randomUUID()}")
        assertThat(originalA).isNotBlank()
        assertThat(originalB).isNotBlank()
        assertThat(status(originalA)).isEqualTo("COMPLETED")
    }

    @Test
    @Order(2)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a human reverse is parked with a pending approval and moves nothing`() {
        approvalForA = RestAssured.given()
            .contentType("application/json")
            .body(reverseBody)
            .post("$TRANSACTIONS/$originalA/reverse")
            .then().statusCode(202)
            .body("status", equalTo("PENDING_APPROVAL"))
            .extract().path<String>("approvalId")
        assertThat(approvalForA).isNotBlank()
        assertThat(reversalCount(originalA)).isZero()
        assertThat(status(originalA)).isEqualTo("COMPLETED")
    }

    @Test
    @Order(3)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the maker cannot approve their own reversal`() {
        requireApproval()
        // SelfApprovalNotAllowedException -> SelfApprovalNotAllowedMapper -> 403 (NOT 422: the
        // exception has a dedicated mapper; settlement/sca flow ITs pin the same status).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$approvalForA")
            .then().statusCode(403)
        // Still pending — the refusal did not decide it.
        assertThat(pendingIds()).contains(approvalForA)
    }

    @Test
    @Order(4)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `a distinct operator sees the queue and approves the exact reversal`() {
        requireApproval()
        assertThat(pendingIds()).contains(approvalForA)
        // The decide door (transaction.approval.decide) is the rego gap this PR closes (investigation
        // §4); here the substituted PDP allows it, and the store returns the bound approval.
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$approvalForA")
            .then().statusCode(200)
            .body("status", equalTo("APPROVED"))
            .body("action", equalTo("transaction.reverse"))
            .body("makerId", equalTo(MAKER))
            .body("decidedBy", equalTo(CHECKER))
            // #4754 binding: the approval is pinned to transaction A, not to reversals in general.
            .body("resourceId", equalTo(originalA))
        // Re-deciding an already-decided approval is a state conflict, not a second decision:
        // InvalidApprovalStateException -> 409 (settlement step 7 shape).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$approvalForA")
            .then().statusCode(409)
    }

    @Test
    @Order(5)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the byte-identical retry executes exactly once`() {
        requireApproval()
        RestAssured.given()
            .header("X-Approval-Id", approvalForA)
            .contentType("application/json")
            .body(reverseBody)
            .post("$TRANSACTIONS/$originalA/reverse")
            .then().statusCode(200)
            .body("id", notNullValue())
        assertThat(reversalCount(originalA)).isEqualTo(1)
        assertThat(status(originalA)).isEqualTo("REVERSED")
    }

    /**
     * Steps 6-7 — the negative pair that makes step 5 mean something: the consumed approval must
     * not execute again, and a different body must not borrow it. Both re-park at 202 (a fresh
     * approval id), and the reversal count proves nothing executed.
     */
    @Test
    @Order(6)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `replaying the consumed approval re-parks instead of executing twice`() {
        requireApproval()
        val replay = RestAssured.given()
            .header("X-Approval-Id", approvalForA)
            .contentType("application/json")
            .body(reverseBody)
            .post("$TRANSACTIONS/$originalA/reverse")
            .then().statusCode(202)
            .extract()
        assertThat(replay.path<String>("approvalId"))
            .describedAs("an EXECUTED approval is re-issued, never re-honoured")
            .isNotEqualTo(approvalForA)
        assertThat(reversalCount(originalA)).isEqualTo(1)
        assertThat(status(originalA)).isEqualTo("REVERSED")
    }

    @Test
    @Order(7)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a tampered body cannot borrow the approval granted for the exact request`() {
        requireApproval()
        val tampered = reverseBody + mapOf("reason" to "tampered reason")
        val fresh = RestAssured.given()
            .header("X-Approval-Id", approvalForA)
            .contentType("application/json")
            .body(tampered)
            .post("$TRANSACTIONS/$originalA/reverse")
            .then().statusCode(202)
            .extract()
        assertThat(fresh.path<String>("approvalId")).isNotEqualTo(approvalForA)
        assertThat(reversalCount(originalA)).isEqualTo(1)
    }

    /**
     * Step 8 — the machine-identity negative control (#15748 Review Focus). sepa-payment's
     * automated R-transaction return carries the exemption entry this PR adds to
     * `rules.yaml four_eyes.exemptions`, so over real HTTP it must go STRAIGHT THROUGH: 200, a
     * reversal row, and no approval by that maker ever appearing in the pending queue. Without the
     * exemption the same call would answer 202 and park automation indistinguishably — the exact
     * failure ADR-0280 recorded. The bare-username `@TestSecurity` is the module's existing M2M
     * mechanism (as in `SettlementFourEyesFlowIT` steps 4-5); the exemption keys on principal.id,
     * which is what it sets.
     */
    @Test
    @Order(8)
    @TestSecurity(user = SEPA_PAYMENT, roles = ["ROLE_API"])
    fun `the exempt sepa-payment reversal executes without parking`() {
        val machineBody = mapOf(
            "idempotencyKey" to "four-eyes-rev-b-m2m-${UUID.randomUUID()}",
            "reason" to "sepa return path",
        )
        RestAssured.given()
            .contentType("application/json")
            .body(machineBody)
            .post("$TRANSACTIONS/$originalB/reverse")
            .then().statusCode(200)
            .body("id", notNullValue())
        assertThat(reversalCount(originalB)).isEqualTo(1)
    }

    @Test
    @Order(9)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `the machine reversal minted no pending approval`() {
        // Positive control for step 8's discriminator: the exemption prevented parking entirely, so
        // the queue shows no approval made by the service account — a parked M2M call would have
        // left exactly such a row here (settlement's mapped-field extraction shape).
        val makers: List<String> = RestAssured.given()
            .get("$APPROVALS?limit=200")
            .then().statusCode(200)
            .extract().path("makerId")
        assertThat(makers)
            .describedAs("an exempted M2M caller must never park a PENDING_APPROVAL row")
            .doesNotContain(SEPA_PAYMENT)
    }

    private fun createDebit(idempotencyKey: String): String = RestAssured.given()
        .contentType("application/json")
        .body(
            mapOf(
                "idempotencyKey" to idempotencyKey,
                "type" to "DEBIT",
                "sourceAccountId" to "${UUID.randomUUID()}",
                "amount" to "150.00",
                "currencyCode" to "CZK",
                "description" to "four-eyes flow IT debit",
                "valueDate" to VALUE_DATE.toString(),
            ),
        )
        .post(TRANSACTIONS)
        .then().statusCode(201)
        .extract().path<String>("id")

    private fun pendingIds(): List<String> = RestAssured.given()
        .get("$APPROVALS?limit=200")
        .then().statusCode(200)
        .extract().jsonPath().getList("id")

    private fun reversalCount(originalId: String): Long = scalar(
        "SELECT count(*) FROM transactions WHERE reversal_of = ?::uuid",
        originalId,
    )

    private fun status(id: String): String = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT status FROM transactions WHERE id = ?::uuid").use { query ->
            query.setObject(1, UUID.fromString(id))
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getString(1)
            }
        }
    }

    private fun scalar(sql: String, id: String): Long = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { query ->
            query.setObject(1, UUID.fromString(id))
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun requireApproval() {
        assertThat(approvalForA).describedAs("the maker stage must have created an approval").isNotBlank()
    }

    private companion object {
        const val MAKER = "transaction-test-maker"
        const val CHECKER = "transaction-test-checker"
        const val SEPA_PAYMENT = "service-account-openbank-sepa-payment"
        const val TRANSACTIONS = "/api/v1/transactions"
        const val APPROVALS = "/api/v1/transactions/approvals"

        /** Fixed once per run: the retry in step 5 must be byte-identical, value date included. */
        val VALUE_DATE: LocalDate = LocalDate.now()

        /** One reversal is one fixed body — [reverseBody] is what steps 2, 5, 6 and (tampered) 7 send. */
        val reverseBody = mapOf(
            "idempotencyKey" to "four-eyes-reverse-${UUID.randomUUID()}",
            "reason" to "four-eyes flow IT reversal",
        )

        var originalA: String = ""
        var originalB: String = ""
        var approvalForA: String = ""
    }
}
