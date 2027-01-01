// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.it

import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTestProfile
import io.restassured.RestAssured.given
import io.restassured.filter.log.LogDetail
import io.restassured.http.ContentType
import io.restassured.response.ValidatableResponse
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.hamcrest.Matchers.equalTo
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Each profile needs one backing database and broker, not the global resources for every other class. */
abstract class RecallProfile(private val db: String) : QuarkusTestProfile {
    override fun disableGlobalTestResources() = true

    // libs-testing defaults native review off for unrelated simulations. Exercise the real gate here.
    override fun getConfigOverrides(): Map<String, String> = mapOf("authz.four-eyes.native" to "true")

    override fun testResources() = listOf(
        QuarkusTestProfile.TestResourceEntry(PostgresRedpandaRedisTestResource::class.java, mapOf("db" to db)),
    )

    override fun getEnabledAlternatives() = setOf<Class<*>>(RecallPolicy::class.java, RecallClock::class.java)
}

/** Annotation claims are literals. Keep the two separate test sessions and the native retry on the same clock. */
@Alternative
@ApplicationScoped
class RecallClock : Clock() {
    override fun instant(): Instant = Instant.ofEpochSecond(STEP_UP.toLong())
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = fixed(instant(), zone)

    companion object {
        const val STEP_UP = "1767225600"
    }
}

/** Only the OPA sidecar is replaced in the two recall profiles. The service verifies two test identities and a real stored binding. */
@Alternative
@ApplicationScoped
class RecallPolicy : PolicyDecisionPoint {
    override suspend fun allow(query: AuthzQuery): AuthzDecision = AuthzDecision(
        allow = "ROLE_OPERATOR" in query.principal.roles &&
            query.action in setOf(
                "sctInstPayment.create",
                "sctInstPayment.read",
                "sctInstPayment.list",
                "sctInstPayment.recall",
                "sctInstPayment.approval.read",
                "sctInstPayment.approval.decide",
            ),
    )
}

/** Keep the exact request across three separately authenticated HTTP steps. */
class RecallReview(val paymentId: String, private val reason: String) {
    private lateinit var approvalId: String
    private val recall = "/api/v1/sepa-instant/$paymentId/recall"
    private val review: String get() = "/api/v1/sepa-instant/approvals/$approvalId/review"

    fun propose() {
        approvalId = given().contentType(ContentType.JSON).body(mapOf("reason" to reason)).post(recall)
            .then().log().ifValidationFails(LogDetail.BODY).statusCode(202).body("status", equalTo("PENDING_APPROVAL"))
            .extract().path<String>("approvalId")
        given().get(review).then().statusCode(403)
    }

    fun approve() {
        val proposal = given().get(review).then().log().ifValidationFails(LogDetail.BODY).statusCode(200)
            .body("approval.action", equalTo("sctInstPayment.recall"))
            .body("approval.resourceId", equalTo(paymentId))
            .extract().jsonPath()
        val decision = mapOf(
            "approve" to true,
            "requestFingerprint" to proposal.getString("requestFingerprint"),
            "action" to proposal.getString("approval.action"),
            "createdAt" to proposal.getString("approval.createdAt"),
        )
        given().contentType(ContentType.JSON).body(decision).patch(review)
            .then().log().ifValidationFails(LogDetail.BODY).statusCode(200).body("status", equalTo("APPROVED"))
    }

    fun retry(): ValidatableResponse = given().contentType(ContentType.JSON)
        .header("X-Approval-Id", approvalId).body(mapOf("reason" to reason)).post(recall).then()
}
