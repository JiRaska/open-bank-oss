// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.integration

import com.openbank.consent.it.ConsentPostgresRedisTestResource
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
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID
import javax.sql.DataSource

/**
 * The #15748 acceptance for `consent.grant` and `consent.revoke`, over real HTTP against the real
 * Postgres + Valkey stack this service's `openbank.approval.store: redis` needs: a human maker
 * parks at 202 for BOTH flagged verbs, a distinct checker releases each via the service's own
 * `ApprovalResource`, the byte-identical retry executes exactly once, replays and tampered bodies
 * re-park without mutating anything, and the exempted M2M identity
 * (`service-account-openbank-services`, the party-service marketing forwarder) grants WITHOUT
 * parking — the exemption proven at the HTTP layer, not just in rego.
 *
 * Mirrors `SettlementFourEyesFlowIT` / `ScaFourEyesFlowIT` for the flow shape and
 * `MergeSweepApprovalBindingIT` for substituting the unreachable sidecar PDP via a CDI
 * alternative. Ordered steps, because maker ≠ checker is enforced by `ApprovalStore.decide`
 * itself. Statuses read off the shipping code, not guessed:
 * - maker self-decision → **403** (libs `SelfApprovalNotAllowedMapper`, the ONLY mapper for that
 *   exception — settlement/sca pin the same);
 * - re-deciding a decided approval → **409** (`InvalidApprovalStateMapper`);
 * - retry of a CONSUMED approval at the flagged endpoint → **fresh 202, new approvalId**, and the
 *   `consents` row count / status assertions around each are what make those discriminating.
 *
 * Which callers the DEPLOYED bundle exempts (edge, services and psd2 per action, humans still flagged,
 * edge/shared still DENIED outside their resource-scoped doors) is measured with `opa eval`
 * against the regenerated bundle — Task 1's matrix, cases C1-C7. This IT proves the interceptor +
 * store + endpoints consume such decisions end to end.
 */
@QuarkusTest
@QuarkusTestResource(ConsentPostgresRedisTestResource::class)
@TestProfile(ConsentGrantFourEyesFlowIT.FourEyesProfile::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ConsentGrantFourEyesFlowIT {

    /**
     * Stands in for the OPA sidecar (same reasoning as `MergeSweepApprovalBindingIT.AlwaysFourEyesPdp`
     * and its scoping warning): allow everything, flag `consent.grant`/`consent.revoke` — the two
     * money-path-scope verbs of this service per `rules.yaml four_eyes.verbs` — EXCEPT the three
     * identities committed under `four_eyes.exemptions["consent.grant"|"consent.revoke"]` for
     * #15748 (`service-account-openbank-edge`, `service-account-openbank-services`, `service-account-openbank-psd2`). Keyed on
     * `(action, principal.id)` exactly like `rest.rego four_eyes_exempt` — the exemption carries no
     * resource dimension, and the resource-scoped ALLOW doors stay measured by opa eval, not here.
     * `consent.read`, `consent.activate` and `consent.approval.*` stay unflagged: flagging decide
     * would park the checker's own decision (circular four-eyes, pinned against in Task 1's rego).
     */
    @Alternative
    @Priority(1)
    @ApplicationScoped
    class FourEyesConsentPdp : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision = AuthzDecision(
            allow = true,
            attributes = mapOf(
                "four_eyes_required" to
                    (query.action in FLAGGED_ACTIONS && query.principal.id !in EXEMPT_M2M_CALLERS),
            ),
        )

        companion object {
            private val FLAGGED_ACTIONS = setOf("consent.grant", "consent.revoke")
            private val EXEMPT_M2M_CALLERS = setOf(
                "service-account-openbank-psd2",
                "service-account-openbank-edge",
                "service-account-openbank-services",
            )
        }
    }

    class FourEyesProfile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "authz.enforce" to "true",
            "authz.four-eyes.enforce" to "true",
            // Consistent with the module's own precedents: ConsentOutboxClaimIT.NoDispatchProfile
            // and ScaFourEyesFlowIT quiet the scheduler and outbox dispatcher so nothing contends
            // for the reactive pool mid-flow. Scoped to THIS profile, never to the module.
            "quarkus.scheduler.enabled" to "false",
            "openbank.outbox.dispatch-enabled" to "false",
        )

        override fun getEnabledAlternatives() = setOf<Class<*>>(FourEyesConsentPdp::class.java)
    }

    @Inject
    lateinit var dataSource: DataSource

    /**
     * Step 1 — the machine-identity control, and it seeds the revoke fixture: the exempted shared
     * client grants its fixed marketing-comms consent (GDPR-only scope, ADR-0205 D1 → born ACTIVE)
     * STRAIGHT THROUGH at 201 — no 202, real row. Without the exemption this exact call would
     * park, which is the ADR-0280 failure the rollout must not repeat. Bare-username
     * `@TestSecurity(user = "service-account-…", roles = ["ROLE_API"])` is this module's existing
     * M2M mechanism (`SuppressionAuthenticationIT`); the exemption keys on principal.id.
     */
    @Test
    @Order(1)
    @TestSecurity(user = SERVICES, roles = ["ROLE_API"])
    fun `the exempt marketing forwarder grants without parking`() {
        machineConsentId = RestAssured.given()
            .contentType("application/json")
            .body(marketingBody)
            .post(CONSENTS)
            .then().statusCode(201)
            .body("status", equalTo("ACTIVE"))
            .body("granteeId", equalTo(MARKETING_GRANTEE))
            .extract().path<String>("id")
        assertThat(machineConsentId).isNotBlank()
        assertThat(consentCount(machineParty)).isEqualTo(1)
    }

    @Test
    @Order(2)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a human grant is parked and creates no consent`() {
        grantApprovalId = RestAssured.given()
            .header("X-Request-ID", requestKey)
            .contentType("application/json")
            .body(grantBody)
            .post(CONSENTS)
            .then().statusCode(202)
            .body("status", equalTo("PENDING_APPROVAL"))
            .extract().path<String>("approvalId")
        assertThat(grantApprovalId).isNotBlank()
        assertThat(consentCount(humanParty)).isZero()
    }

    @Test
    @Order(3)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a human revoke of the machine-granted consent is parked too`() {
        revokeApprovalId = revokeCall(approvalId = null)
            .then().statusCode(202)
            .body("status", equalTo("PENDING_APPROVAL"))
            .extract().path<String>("approvalId")
        assertThat(revokeApprovalId).isNotBlank()
        assertThat(revokeApprovalId).isNotEqualTo(grantApprovalId)
        // Parked: the machine's ACTIVE consent is untouched.
        assertThat(consentStatus(machineConsentId)).isEqualTo("ACTIVE")
    }

    @Test
    @Order(4)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the maker cannot approve their own grant`() {
        requireApproval(grantApprovalId)
        // SelfApprovalNotAllowedException -> dedicated mapper -> 403, not 422 (the exception has
        // its own libs mapper; settlement step 3 / sca step 2 assert the same).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$grantApprovalId")
            .then().statusCode(403)
        assertThat(pendingIds()).contains(grantApprovalId)
    }

    @Test
    @Order(5)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `a distinct checker sees the queue and approves the grant bound to its grantee`() {
        requireApproval(grantApprovalId)
        assertThat(pendingIds()).contains(grantApprovalId)
        // The consent decide door is eval-verified ALLOW for a human operator (matrix case C7).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$grantApprovalId")
            .then().statusCode(200)
            .body("status", equalTo("APPROVED"))
            .body("action", equalTo("consent.grant"))
            .body("makerId", equalTo(MAKER))
            .body("decidedBy", equalTo(CHECKER))
            // resource = "#request.granteeId" on the endpoint (ADR-0206 D2): the approval binds to
            // THIS grant's grantee, mirroring the #4754 lesson the machine door depends on.
            .body("resourceId", equalTo(GRANTEE))
        // Re-deciding a decided approval: InvalidApprovalStateException -> 409.
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$grantApprovalId")
            .then().statusCode(409)
    }

    @Test
    @Order(6)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the byte-identical grant retry executes exactly once`() {
        requireApproval(grantApprovalId)
        // #10916 idempotency interacts safely here: the parked first attempt never reached the
        // handler, so the X-Request-ID key was never reserved — the approved retry is the FIRST
        // reservation and the only execution.
        consentId = RestAssured.given()
            .header("X-Approval-Id", grantApprovalId)
            .header("X-Request-ID", requestKey)
            .contentType("application/json")
            .body(grantBody)
            .post(CONSENTS)
            .then().statusCode(201)
            .body("id", notNullValue())
            .body("status", equalTo("PENDING_SCA"))
            .extract().path<String>("id")
        assertThat(consentCount(humanParty)).isEqualTo(1)
    }

    @Test
    @Order(7)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `replaying the consumed grant approval re-parks and creates no second consent`() {
        requireApproval(grantApprovalId)
        val replay = RestAssured.given()
            .header("X-Approval-Id", grantApprovalId)
            .header("X-Request-ID", requestKey)
            .contentType("application/json")
            .body(grantBody)
            .post(CONSENTS)
            .then().statusCode(202)
            .extract()
        assertThat(replay.path<String>("approvalId"))
            .describedAs("an EXECUTED approval is re-issued, never re-honoured")
            .isNotEqualTo(grantApprovalId)
        assertThat(consentCount(humanParty)).isEqualTo(1)
    }

    @Test
    @Order(8)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `a tampered body cannot borrow the approved grant`() {
        requireApproval(grantApprovalId)
        val tampered = grantBody.replace("\"granteeName\":\"IT TPP\"", "\"granteeName\":\"IT TPP tampered\"")
        val fresh = RestAssured.given()
            .header("X-Approval-Id", grantApprovalId)
            .header("X-Request-ID", requestKey)
            .contentType("application/json")
            .body(tampered)
            .post(CONSENTS)
            .then().statusCode(202)
            .extract()
        assertThat(fresh.path<String>("approvalId")).isNotEqualTo(grantApprovalId)
        assertThat(consentCount(humanParty)).isEqualTo(1)
    }

    @Test
    @Order(9)
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `the same decide endpoint releases the parked revoke`() {
        requireApproval(revokeApprovalId)
        // One decide endpoint covers every gated action of the service (ApprovalResource kdoc);
        // the revoke approval carries the grantee resource the human caller passed (?granteeId=).
        RestAssured.given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .patch("$APPROVALS/$revokeApprovalId")
            .then().statusCode(200)
            .body("status", equalTo("APPROVED"))
            .body("action", equalTo("consent.revoke"))
            .body("resourceId", equalTo(MARKETING_GRANTEE))
    }

    @Test
    @Order(10)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `the byte-identical revoke executes exactly once`() {
        requireApproval(revokeApprovalId)
        revokeCall(approvalId = revokeApprovalId)
            .then().statusCode(200)
            .body("status", equalTo("REVOKED"))
        assertThat(consentStatus(machineConsentId)).isEqualTo("REVOKED")
    }

    @Test
    @Order(11)
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    fun `replaying the consumed revoke approval re-parks and cannot double-revoke`() {
        requireApproval(revokeApprovalId)
        val replay = revokeCall(approvalId = revokeApprovalId)
            .then().statusCode(202)
            .extract()
        assertThat(replay.path<String>("approvalId")).isNotEqualTo(revokeApprovalId)
        assertThat(consentStatus(machineConsentId)).isEqualTo("REVOKED")
        // Queue-level negative control for step 1: the exempt machine never parked anything.
        val makers: List<String> = RestAssured.given()
            .get("$APPROVALS?limit=200")
            .then().statusCode(200)
            .extract().path("makerId")
        assertThat(makers)
            .describedAs("an exempted M2M caller must never park a PENDING_APPROVAL row")
            .doesNotContain(SERVICES)
    }

    /** The revoke the human maker sends — retry must be IDENTICAL, path/query/body included. */
    private fun revokeCall(approvalId: String?) = RestAssured.given()
        .apply { approvalId?.let { header("X-Approval-Id", it) } }
        .contentType("application/json")
        .queryParam("partyId", machineParty.toString())
        .queryParam("granteeId", MARKETING_GRANTEE)
        .body(mapOf("reason" to "four-eyes flow IT revoke"))
        .delete("$CONSENTS/$machineConsentId")

    private fun consentCount(partyId: UUID): Int = count(
        "SELECT count(*) FROM consents WHERE party_id = ?",
        partyId,
    )

    private fun consentStatus(id: String): String = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT status FROM consents WHERE id = ?").use { query ->
            query.setObject(1, UUID.fromString(id))
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getString(1)
            }
        }
    }

    private fun count(sql: String, partyId: UUID): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { query ->
            query.setObject(1, partyId)
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    private fun pendingIds(): List<String> = RestAssured.given()
        .get("$APPROVALS?limit=200")
        .then().statusCode(200)
        .extract().path("id")

    private fun requireApproval(approvalId: String) {
        assertThat(approvalId).describedAs("the maker stage must have created an approval").isNotBlank()
    }

    private companion object {
        const val MAKER = "consent-test-maker"
        const val CHECKER = "consent-test-checker"
        const val SERVICES = "service-account-openbank-services"
        const val CONSENTS = "/api/v1/consents"
        const val APPROVALS = "/api/v1/consents/approvals"
        const val MARKETING_GRANTEE = "party-service:marketing-comms"
        const val GRANTEE = "tpp-four-eyes-it"
        const val VALID_TO = "2099-01-01T00:00:00Z"

        val machineParty: UUID = UUID.randomUUID()
        val humanParty: UUID = UUID.randomUUID()
        val requestKey: String = "four-eyes-grant-${UUID.randomUUID()}"

        // The marketing forwarder's own shape: GDPR-only scope (born ACTIVE, ADR-0205 D1), fixed
        // grantee the identity-scoped door is scoped to.
        val marketingBody =
            """{"partyId":"$machineParty","granteeId":"$MARKETING_GRANTEE","granteeType":"INTERNAL_SERVICE",""" +
                """"granteeName":"Party service marketing forwarder","scopes":["MARKETING_COMMS_EMAIL"],""" +
                """"accountIbans":null,"validTo":"$VALID_TO"}"""

        // One fixed grant body: the approved retry (steps 6-8) replays it verbatim — the X-Request-ID
        // is itself a method argument and part of the request fingerprint.
        val grantBody =
            """{"partyId":"$humanParty","granteeId":"$GRANTEE","granteeType":"TPP","granteeName":"IT TPP",""" +
                """"scopes":["ACCOUNTS_READ"],"accountIbans":["CZ6508000000192000145399"],"validTo":"$VALID_TO"}"""

        var machineConsentId: String = ""
        var consentId: String = ""
        var grantApprovalId: String = ""
        var revokeApprovalId: String = ""
    }
}
