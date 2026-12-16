// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/**
 * Front-line staff (ROLE_OPERATOR, ROLE_SUPERVISOR) serve the debtor who ASKED for the protected
 * account: over real HTTP they read the request, file it and record the client's withdrawal. The
 * court notice is evidence that unlocks the duty, so recording it stays legal-only (403 here, also
 * when embedded in the filing), as does every decision (propose, approve, withdrawal confirm). Admin, viewer and a machine holding ROLE_OPERATOR are refused outright.
 * Shares [ProtectedAccountApiIT.Profile], so Quarkus reuses that application instance.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.Profile::class)
class ProtectedAccountFrontlineIT {

    @Inject
    lateinit var dataSource: DataSource

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @Test
    @TestSecurity(user = "frontline-operator", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "frontline-operator"),
            Claim(key = "sub", value = "frontline-operator"),
        ],
    )
    fun `an operator files, reads and records a withdrawal, but never records the notice or decides`() {
        val id = json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        call().get("$PATH/$id").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getString("status")).isEqualTo("AWAITING_COURT_NOTICE") }
        call().get(PATH).then().statusCode(403)
        json().body(noticeBody()).post("$PATH/$id/court-notice").then().statusCode(403)
        assertThat(db.status(UUID.fromString(id))).isEqualTo("AWAITING_COURT_NOTICE")

        call().post("$PATH/$id/proposal").then().statusCode(403)
        call().post("$PATH/$id/proposal/approve").then().statusCode(403)
        json().body(mapOf("reason" to "x")).post("$PATH/$id/proposal/reject").then().statusCode(403)

        json().body(mapOf("reason" to "client withdrew at the branch", "documentReference" to "doc-1"))
            .post("$PATH/$id/withdrawal").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getBoolean("withdrawalPending")).isTrue() }
        call().post("$PATH/$id/withdrawal/confirm").then().statusCode(403)
        call().post("$PATH/$id/withdrawal/decline").then().statusCode(403)
        assertThat(db.status(UUID.fromString(id))).isEqualTo("AWAITING_COURT_NOTICE")
    }

    @Test
    @TestSecurity(user = "frontline-operator", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "frontline-operator"),
            Claim(key = "sub", value = "frontline-operator"),
        ],
    )
    fun `an ordinary filing permanently records its operator in the request and outbox`() {
        val id = json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        val requestId = UUID.fromString(id)

        assertThat(
            db.query(
                "SELECT payload::jsonb->>'requestedBy' FROM account_outbox " +
                    "WHERE aggregate_id = ? AND event_type = 'ProtectedAccountRequested'",
                requestId,
            ),
        ).isEqualTo("frontline-operator")
        assertThat(db.query("SELECT requested_by FROM protected_account_requests WHERE id = ?", requestId))
            .isEqualTo("frontline-operator")
    }

    @Test
    @TestSecurity(user = "frontline-supervisor", roles = [SUPERVISOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "frontline-supervisor"),
            Claim(key = "sub", value = "frontline-supervisor"),
        ],
    )
    fun `a supervisor files and reads, but cannot embed the notice or approve`() {
        json().body(requestBody(UUID.randomUUID()) + ("courtNotice" to noticeBody())).post(PATH)
            .then().statusCode(403)
        val id = json().body(requestBody(UUID.randomUUID())).post(PATH)
            .then().statusCode(201).extract().jsonPath().getString("id")
        call().get("$PATH/$id").then().statusCode(200)
        call().get(PATH).then().statusCode(403)
        val pending = db.seedPending(UUID.randomUUID(), today)
        call().post("$PATH/$pending/proposal/approve").then().statusCode(403)
        assertThat(db.status(pending)).isEqualTo("PENDING_APPROVAL")
    }

    @Test
    @TestSecurity(user = "viewer", roles = ["ROLE_VIEWER"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "viewer"),
            Claim(key = "sub", value = "viewer"),
        ],
    )
    fun `a viewer is refused`() = refusedEverywhere()

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "admin"),
        ],
    )
    fun `an admin is refused (ADR-0397 D5)`() = refusedEverywhere()

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [OPERATOR, SUPERVISOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "sub", value = "sa"),
        ],
    )
    fun `a machine holding the front-line roles is refused`() = refusedEverywhere()

    private fun refusedEverywhere() {
        val pending = db.seedPending(UUID.randomUUID(), today)
        call().get("$PATH/$pending").then().statusCode(403)
        json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(403)
        json().body(noticeBody()).post("$PATH/$pending/court-notice").then().statusCode(403)
        json().body(mapOf("reason" to "r", "documentReference" to "d")).post("$PATH/$pending/withdrawal")
            .then().statusCode(403)
        assertThat(db.status(pending)).isEqualTo("PENDING_APPROVAL")
    }

    private fun call(): RequestSpecification = given().header("Idempotency-Key", UUID.randomUUID().toString())

    private fun json(): RequestSpecification = call().contentType(ContentType.JSON)

    private fun requestBody(party: UUID): Map<String, Any> = mapOf(
        "partyId" to party,
        "debtorLegalName" to "Jan Dlužník",
        "declaredNoOtherProtectedAccount" to true,
        "requestedOn" to today.toString(),
    )

    private fun noticeBody() = mapOf(
        "reference" to "12 EXE 1/2026",
        "receivedOn" to today.toString(),
        "payerAccount" to "123/0100",
        "enforcedAccount" to "456/0300",
        "sourceMessageId" to "dm-${UUID.randomUUID()}",
    )

    private companion object {
        const val PATH = "/api/v1/protected-account-requests"
        const val OPERATOR = "ROLE_OPERATOR"
        const val SUPERVISOR = "ROLE_SUPERVISOR"
        const val UI = "openbank-admin-ui"
    }
}
