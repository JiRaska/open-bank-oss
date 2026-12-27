// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.it.PostgresRedpandaTestResource
import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.math.BigDecimal
import java.util.UUID

/**
 * The #15748 acceptance for the two money-moving balance actions, over real HTTP: a human maker
 * parks at 202 for BOTH `balance.credit` and `balance.debit` (one shared decide endpoint serves
 * them, per the service's `ApprovalResource`), a distinct checker releases each, the byte-identical
 * retry executes exactly once each, and the two exempted M2M identities
 * (`service-account-openbank-settlement`, `service-account-openbank-services`) move money
 * WITHOUT parking — the exemption proven at the HTTP layer, not just in rego.
 *
 * Mirrors `SettlementFourEyesFlowIT` / `ScaFourEyesFlowIT` for the flow shape and
 * `MergeSweepApprovalBindingIT` for substituting the unreachable sidecar PDP with a CDI
 * alternative. Real HTTP against the real Postgres + Valkey stack (`PostgresRedpandaTestResource`
 * boots the Redis this service's `openbank.approval.store: redis` needs), not mocked repositories:
 * the 202 / X-Approval-Id / fingerprint / 403 / 409 behaviour all lives behind JAX-RS in
 * `AuthorizeInterceptor` + `RedisApprovalStore`.
 *
 * Statuses read off the shipping code, not guessed:
 * - maker self-decision → **403** (libs-runtime `SelfApprovalNotAllowedMapper` is the only mapper
 *   for `SelfApprovalNotAllowedException`; settlement/sca pin the same).
 * - re-deciding a decided approval → **409** (`InvalidApprovalStateMapper`).
 * - retry of a CONSUMED approval at the flagged endpoint → a **fresh 202 with a new approvalId**
 *   and no second movement (settlement step 9 shape); tampered body → same, via the fingerprint
 *   mismatch (#4754). The booked-balance assertions after each are what make these discriminating.
 *
 * Which actions the deployed bundle flags, and that the two machines are exempt while a human
 * ROLE_OPERATOR stays flagged, is measured with `opa eval` against the regenerated bundle
 * (Task 1's matrix, cases B1-B6); this IT proves the service consumes those decisions end to end.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@TestProfile(BalanceAdjustFourEyesFlowIT.FourEyesProfile::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class BalanceAdjustFourEyesFlowIT {

    /**
     * Stands in for the OPA sidecar (same reasoning as `MergeSweepApprovalBindingIT`): allow
     * everything, and flag `balance.credit`/`balance.debit` — the two money-path verbs this
     * service owns — EXCEPT for the two identities in `rules.yaml
     * four_eyes.exemptions["balance.credit|debit"]` as committed for #15748. Keyed on
     * `(action, principal.id)` exactly like `rest.rego four_eyes_exempt`; never a role and never
     * `principal.type` (AZ-02). Reads (`balance.read`), `balance.initialize` and the
     * `balance.approval.*` checker actions stay unflagged — flagging `*.approval.decide` would
     * park the checker's own approval (circular four-eyes, pinned against in Task 1's rego suite).
     */
    @Alternative
    @Priority(1)
    @ApplicationScoped
    class FourEyesMovePdp : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision = AuthzDecision(
            allow = true,
            attributes = mapOf(
                "four_eyes_required" to
                    (query.action in FLAGGED_ACTIONS && query.principal.id !in EXEMPT_M2M_CALLERS),
            ),
        )

        companion object {
            private val FLAGGED_ACTIONS = setOf("balance.credit", "balance.debit")

            /** settlement (dedicated) + shared backend client — the exact two ids T1 committed. */
            private val EXEMPT_M2M_CALLERS = setOf(
                "service-account-openbank-settlement",
                "service-account-openbank-services",
            )
        }
    }

    class FourEyesProfile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "authz.enforce" to "true",
            "authz.four-eyes.enforce" to "true",
            // This module's DB-touching @Scheduled beans (hold expiry, value-date roll, outbox
            // dispatcher) contend with the flow for the reactive pool — the starvation lesson
            // MergeSweepApprovalBindingIT records verbatim. Scoped to THIS profile only.
            "quarkus.scheduler.enabled" to "false",
        )

        override fun getEnabledAlternatives() = setOf<Class<*>>(FourEyesMovePdp::class.java)
    }

    /**
     * Step 1 seeds two CZK pockets via `balance.initialize` — not a four-eyes verb, so seeding
     * must execute immediately (the 201s are a control, as in the transaction IT's step 1).
     */
    @Test
    @Order(1)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `initialize is not a four-eyes action and seeds the pockets`() {
        initialize(ACCOUNT, "1000.00")
        initialize(MACHINE_ACCOUNT, "0.00")
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1000.00"))
    }

    @Test
    @Order(2)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a human credit is parked and moves nothing`() {
        creditApprovalId = RestAssured.given()
            .contentType("application/json")
            .body(creditBody)
            .post("$BALANCES/$ACCOUNT/credit")
            .then().statusCode(202)
            .body("status", equalTo("PENDING_APPROVAL"))
            .extract().path<String>("approvalId")
        assertThat(creditApprovalId).isNotBlank()
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1000.00"))
    }

    @Test
    @Order(3)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a human debit is parked too - both flagged verbs, one shared queue`() {
        debitApprovalId = RestAssured.given()
            .contentType("application/json")
            .body(debitBody)
            .post("$BALANCES/$ACCOUNT/debit")
            .then().statusCode(202)
            .body("status", equalTo("PENDING_APPROVAL"))
            .extract().path<String>("approvalId")
        assertThat(debitApprovalId).isNotBlank()
        assertThat(debitApprovalId).isNotEqualTo(creditApprovalId)
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1000.00"))
        assertThat(pendingIds()).contains(creditApprovalId, debitApprovalId)
    }

    @Test
    @Order(4)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the maker cannot approve their own credit`() {
        requireApproval(creditApprovalId)
        // SelfApprovalNotAllowedException -> dedicated mapper -> 403 (not 422; settlement step 3
        // and sca step 2 pin the same status for the same exception).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$creditApprovalId")
            .then().statusCode(403)
        assertThat(pendingIds()).contains(creditApprovalId)
    }

    @Test
    @Order(5)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `a distinct checker approves the credit bound to the exact account`() {
        requireApproval(creditApprovalId)
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$creditApprovalId")
            .then().statusCode(200)
            .body("status", equalTo("APPROVED"))
            .body("action", equalTo("balance.credit"))
            .body("makerId", equalTo(MAKER))
            .body("decidedBy", equalTo(CHECKER))
            // resource = "#accountId" on the endpoint: the approval binds to THIS account's credit.
            .body("resourceId", equalTo(ACCOUNT.toString()))
        // Re-deciding a decided approval: InvalidApprovalStateException -> 409 (settlement step 7).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$creditApprovalId")
            .then().statusCode(409)
    }

    @Test
    @Order(6)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the byte-identical credit executes exactly once`() {
        requireApproval(creditApprovalId)
        RestAssured.given()
            .header("X-Approval-Id", creditApprovalId)
            .contentType("application/json")
            .body(creditBody)
            .post("$BALANCES/$ACCOUNT/credit")
            .then().statusCode(200)
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1250.00"))
    }

    @Test
    @Order(7)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `replaying the consumed credit approval re-parks and moves no money`() {
        requireApproval(creditApprovalId)
        val replay = RestAssured.given()
            .header("X-Approval-Id", creditApprovalId)
            .contentType("application/json")
            .body(creditBody)
            .post("$BALANCES/$ACCOUNT/credit")
            .then().statusCode(202)
            .extract()
        assertThat(replay.path<String>("approvalId"))
            .describedAs("an EXECUTED approval is re-issued, never re-honoured")
            .isNotEqualTo(creditApprovalId)
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1250.00"))
    }

    @Test
    @Order(8)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a tampered amount cannot borrow the approved credit`() {
        requireApproval(creditApprovalId)
        val tampered = creditBody + mapOf("amount" to "250.01")
        val fresh = RestAssured.given()
            .header("X-Approval-Id", creditApprovalId)
            .contentType("application/json")
            .body(tampered)
            .post("$BALANCES/$ACCOUNT/credit")
            .then().statusCode(202)
            .extract()
        assertThat(fresh.path<String>("approvalId")).isNotEqualTo(creditApprovalId)
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1250.00"))
    }

    @Test
    @Order(9)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `the same decide endpoint releases the parked debit`() {
        requireApproval(debitApprovalId)
        // One endpoint covers both gated verbs (the service's ApprovalResource kdoc says so).
        // The balance decide door is eval-verified ALLOW for a human operator (matrix case B6).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$debitApprovalId")
            .then().statusCode(200)
            .body("status", equalTo("APPROVED"))
            .body("action", equalTo("balance.debit"))
    }

    @Test
    @Order(10)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the byte-identical debit executes exactly once`() {
        requireApproval(debitApprovalId)
        RestAssured.given()
            .header("X-Approval-Id", debitApprovalId)
            .contentType("application/json")
            .body(debitBody)
            .post("$BALANCES/$ACCOUNT/debit")
            .then().statusCode(200)
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1150.00"))
        val replay = RestAssured.given()
            .header("X-Approval-Id", debitApprovalId)
            .contentType("application/json")
            .body(debitBody)
            .post("$BALANCES/$ACCOUNT/debit")
            .then().statusCode(202)
            .extract()
        assertThat(replay.path<String>("approvalId")).isNotEqualTo(debitApprovalId)
        assertThat(booked(ACCOUNT)).isEqualByComparingTo(BigDecimal("1150.00"))
    }

    /**
     * Machine-identity negative controls (#15748 Review Focus): the two exempted service accounts
     * move money STRAIGHT THROUGH — 200, real movement, no PENDING_APPROVAL row for their makers.
     * Without the exemption these calls would park indistinguishably (the ADR-0280 failure this
     * rollout must not repeat). Bare-username `@TestSecurity` with the realm's ROLE_API is the
     * established M2M test mechanism (`SuppressionAuthenticationIT` in consent, steps 4-5 of
     * `SettlementFourEyesFlowIT`); the exemption keys on principal.id, which is what it sets.
     */
    @Test
    @Order(11)
    @TestSecurity(user = SERVICES, roles = ["ROLE_API"])
    fun `the exempt shared backend client credits without parking`() {
        RestAssured.given()
            .contentType("application/json")
            .body(movement("75.00", "m2m-services-credit"))
            .post("$BALANCES/$MACHINE_ACCOUNT/credit")
            .then().statusCode(200)
        assertThat(booked(MACHINE_ACCOUNT)).isEqualByComparingTo(BigDecimal("75.00"))
    }

    @Test
    @Order(12)
    @TestSecurity(user = SETTLEMENT, roles = ["ROLE_API"])
    fun `the exempt settlement client debits without parking`() {
        RestAssured.given()
            .contentType("application/json")
            .body(movement("30.00", "m2m-settlement-debit"))
            .post("$BALANCES/$MACHINE_ACCOUNT/debit")
            .then().statusCode(200)
        assertThat(booked(MACHINE_ACCOUNT)).isEqualByComparingTo(BigDecimal("45.00"))
    }

    /**
     * Queue-level negative control for steps 11-12 (as CHECKER: the approvals endpoint is
     * ROLE_OPERATOR/ADMIN — a ROLE_API read of it would 403 for the role gate, not the flow).
     */
    @Test
    @Order(13)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `the exempt machines minted no pending approvals`() {
        val makers: List<String> = RestAssured.given()
            .get("$APPROVALS?limit=200")
            .then().statusCode(200)
            .extract().path("makerId")
        assertThat(makers)
            .describedAs("exempted M2M callers must never park a PENDING_APPROVAL row")
            .doesNotContain(SERVICES, SETTLEMENT)
    }

    private fun initialize(accountId: UUID, initialAmount: String) {
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("currency" to "CZK", "initialAmount" to initialAmount))
            .post("$BALANCES/$accountId/initialize")
            .then().statusCode(201)
    }

    /** GET the single-currency pocket — `balance.read` is unflagged, so a checker read is direct. */
    private fun booked(accountId: UUID): BigDecimal {
        val raw: Any = RestAssured.given()
            .get("$BALANCES/$accountId/CZK")
            .then().statusCode(200)
            .extract().jsonPath().get<Any>("bookedAmount")
        return BigDecimal(raw.toString())
    }

    private fun pendingIds(): List<String> = RestAssured.given()
        .get("$APPROVALS?limit=200")
        .then().statusCode(200)
        .extract().path("id")

    private fun requireApproval(approvalId: String) {
        assertThat(approvalId).describedAs("the maker stage must have created an approval").isNotBlank()
    }

    private companion object {
        const val MAKER = "balance-test-maker"
        const val CHECKER = "balance-test-checker"
        const val SERVICES = "service-account-openbank-services"
        const val SETTLEMENT = "service-account-openbank-settlement"
        const val BALANCES = "/api/v1/balances"
        const val APPROVALS = "/api/v1/balances/approvals"
        val ACCOUNT: UUID = UUID.randomUUID()
        val MACHINE_ACCOUNT: UUID = UUID.randomUUID()
        var creditApprovalId: String = ""
        var debitApprovalId: String = ""

        /** Fixed bodies: the approved retry must replay the maker's original request identically. */
        val creditBody = movement("250.00", "four-eyes-credit")
        val debitBody = movement("100.00", "four-eyes-debit")

        fun movement(amount: String, referenceId: String): Map<String, String> =
            mapOf("amount" to amount, "currency" to "CZK", "referenceId" to referenceId)
    }
}
