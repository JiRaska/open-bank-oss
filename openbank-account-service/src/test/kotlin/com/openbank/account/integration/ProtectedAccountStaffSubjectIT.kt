// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.APPROVER
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.INTAKE
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.OFFICER
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.PATH
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.UI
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
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/**
 * Two protected-account steps are by the same person when the username or the token `sub` matches;
 * a step stored without a `sub` supports no decision. Real HTTP and PostgreSQL.
 * Shares [ProtectedAccountApiIT]'s profile, so both classes run against one application.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.Profile::class)
class ProtectedAccountStaffSubjectIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var courtNotices: VerifiedCourtNotice

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @BeforeEach
    fun verifiedNotice() {
        courtNotices.result = NoticeVerification.VERIFIED
        courtNotices.evidenceVersion = TEST_EVIDENCE_VERSION
    }

    @Test
    @TestSecurity(user = "renamed-maker", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "renamed-maker"),
            Claim(key = "sub", value = "legal-maker"),
        ],
    )
    fun `a maker whose username changed since the proposal still cannot decide it`() {
        val id = db.seedPending(UUID.randomUUID(), today)

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(403)
        json().body(mapOf("reason" to "x")).post("$PATH/$id/proposal/reject").then().statusCode(403)

        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
        assertThat(db.outboxTypes(id)).isEmpty()
    }

    @Test
    @TestSecurity(user = "legal-maker", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-maker"),
            Claim(key = "sub", value = "someone-new"),
        ],
    )
    fun `someone who received the maker's former username is refused too`() {
        val id = db.seedPending(UUID.randomUUID(), today)

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(403)

        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-approver"),
        ],
    )
    fun `an approver whose token names no subject is refused`() {
        val id = db.seedPending(UUID.randomUUID(), today)

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(403)

        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-approver"),
            Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `a proposal stored without a subject is refused, then rejected and proposed again`() {
        val id = db.seedPending(UUID.randomUUID(), today)
        db.sql("UPDATE protected_account_requests SET proposed_by_sub = NULL WHERE id = ?", id)

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(403)
        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")

        json().body(mapOf("reason" to "propose again")).post("$PATH/$id/proposal/reject").then().statusCode(200)
        protectedRequest().post("$PATH/$id/proposal").then().statusCode(200)
        assertThat(db.query("SELECT proposed_by_sub FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo("legal-approver")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [INTAKE, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-approver"),
            Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `a notice stored without its recorder's subject is recorded again with the same facts only`() {
        val id = UUID.fromString(
            json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
                .extract().jsonPath().getString("id"),
        )
        val notice = noticeBody()
        json().body(notice).post("$PATH/$id/court-notice").then().statusCode(200)
        db.sql(
            "UPDATE protected_account_requests SET court_notice_recorded_by = 'intake-old', " +
                "court_notice_recorded_by_sub = NULL WHERE id = ?",
            id,
        )

        json().body(notice + ("reference" to "other")).post("$PATH/$id/court-notice").then().statusCode(422)
        json().body(notice).post("$PATH/$id/court-notice").then().statusCode(200)

        assertThat(db.query("SELECT court_notice_recorded_by_sub FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo("legal-approver")
        assertThat(
            db.query("SELECT court_notice_superseded_recorded_by FROM protected_account_requests WHERE id = ?", id),
        ).isEqualTo("intake-old")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-approver"),
            Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `only the approver's subject resumes an interrupted opening`() {
        val id = db.seedPending(UUID.randomUUID(), today)
        db.sql(
            "UPDATE protected_account_requests SET status = 'OPENING', approved_by = 'legal-approver' WHERE id = ?",
            id,
        )

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(422)

        assertThat(db.status(id)).isEqualTo("OPENING")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-approver"),
            Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `an opening nobody can resume is rejected, and an account it opened rules out withdrawal`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        val opened = protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200)
            .extract().jsonPath().getString("accountId")
        // An older replica that stopped between the opening and recording the account.
        db.sql(
            "UPDATE protected_account_requests SET status = 'OPENING', opened_account_id = NULL, " +
                "account_id = NULL, established_on = NULL, approved_by = 'earlier-approver' WHERE id = ?",
            id,
        )

        json().body(mapOf("reason" to "take the steps again")).post("$PATH/$id/proposal/reject").then().statusCode(200)
        assertThat(db.status(id)).isEqualTo("READY")
        assertThat(db.query("SELECT approved_by FROM protected_account_requests WHERE id = ?", id)).isNull()

        json().body(mapOf("reason" to "debtor withdrew", "documentReference" to "doc-1"))
            .post("$PATH/$id/withdrawal").then().statusCode(422)
        // A withdrawal an older replica recorded meanwhile cannot be confirmed either.
        db.sql(
            "UPDATE protected_account_requests SET withdrawal_requested_by = 'w', withdrawal_requested_by_sub = 'w', " +
                "withdrawal_reason = 'x', withdrawal_document_ref = 'doc-1', withdrawal_requested_at = now() " +
                "WHERE id = ?",
            id,
        )
        protectedRequest().post("$PATH/$id/withdrawal/confirm").then().statusCode(422)
        assertThat(db.status(id)).isEqualTo("READY")
        assertThat(db.query("SELECT id FROM accounts WHERE party_id = ?", party)).isEqualTo(opened)
    }

    @Test
    @TestSecurity(user = "front-desk", roles = [INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-desk"),
            Claim(key = "sub", value = FILER_SUBJECT),
        ],
    )
    fun `the detail names the filer and the entered account, and no answer or event carries the subject`() {
        val party = UUID.randomUUID()
        val account = db.seedAccount(party)

        val created = json().body(requestBody(party) + ("enforcedAccountId" to account)).post(PATH)
            .then().statusCode(201).extract()
        val id = UUID.fromString(created.jsonPath().getString("id"))
        json().body(noticeBody()).post("$PATH/$id/court-notice").then().statusCode(200)
        val detail = protectedRequest().get("$PATH/$id").then().statusCode(200).extract()

        listOf(created, detail).forEach {
            assertThat(it.jsonPath().getString("requestedBy")).isEqualTo("front-desk")
            assertThat(it.jsonPath().getString("enforcedAccountId")).isEqualTo(account.toString())
            assertThat(it.asString()).doesNotContain(FILER_SUBJECT)
        }
        // Positive control: the subject was stored, so its absence above means it was withheld.
        assertThat(db.query("SELECT court_notice_recorded_by_sub FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo(FILER_SUBJECT)
        assertThat(db.query("SELECT string_agg(payload::text, ' ') FROM account_outbox WHERE aggregate_id = ?", id))
            .contains("front-desk").doesNotContain(FILER_SUBJECT)
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-approver"),
            Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `an approver reads who filed a pending request, and null for one stored without a filer`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        fun detail() = protectedRequest().get("$PATH/$id").then().statusCode(200).extract().jsonPath()

        assertThat(detail().getString("requestedBy")).isNull()
        assertThat(detail().getString("enforcedAccountId")).isNull()

        val account = db.seedAccount(party)
        db.sql(
            "UPDATE protected_account_requests SET requested_by = 'front-desk', debtor_enforced_account_id = ? " +
                "WHERE id = ?",
            account,
            id,
        )
        assertThat(detail().getString("requestedBy")).isEqualTo("front-desk")
        assertThat(detail().getString("enforcedAccountId")).isEqualTo(account.toString())
    }

    @Test
    fun `the database refuses one subject on both sides and drops a subject left behind by a username change`() {
        val id = db.seedPending(UUID.randomUUID(), today)
        listOf(
            "UPDATE protected_account_requests SET proposed_by_sub = 'intake-x' WHERE id = ?",
            "UPDATE protected_account_requests SET approved_by_sub = 'legal-maker' WHERE id = ?",
            "UPDATE protected_account_requests SET approved_by_sub = 'intake-x' WHERE id = ?",
            "UPDATE protected_account_requests SET withdrawal_requested_by_sub = 'legal-maker' WHERE id = ?",
            "UPDATE protected_account_requests SET withdrawal_requested_by_sub = 'w', " +
                "withdrawal_confirmed_by_sub = 'w' WHERE id = ?",
            "UPDATE protected_account_requests SET redesignation_requested_by_sub = 'r', " +
                "redesignation_confirmed_by_sub = 'r' WHERE id = ?",
            "UPDATE protected_account_requests SET redesignation_designated_by_sub = 'd', " +
                "redesignation_confirmed_by_sub = 'd' WHERE id = ?",
        ).forEach { statement ->
            assertThatThrownBy { db.sql(statement, id) }.describedAs(statement).hasMessageContaining("_sub")
        }
        // Nor the username that first took a step which was taken again.
        listOf(
            "UPDATE protected_account_requests SET court_notice_superseded_recorded_by = 'legal-maker' WHERE id = ?",
            "UPDATE protected_account_requests SET redesignation_superseded_requested_by = 'r', " +
                "redesignation_confirmed_by = 'r' WHERE id = ?",
        ).forEach { statement ->
            assertThatThrownBy { db.sql(statement, id) }.describedAs(statement).hasMessageContaining("superseded")
        }

        // What an older replica writes: the username alone.
        val withdrawing = db.seedPending(UUID.randomUUID(), today, withdrawalBy = "intake-w")
        listOf(
            "court_notice_recorded_by",
            "proposed_by",
            "approved_by",
            "withdrawal_requested_by",
            "withdrawal_confirmed_by",
            "redesignation_confirmed_by",
        ).forEach { step ->
            fun sub() = db.query("SELECT ${step}_sub FROM protected_account_requests WHERE id = ?", withdrawing)
            db.sql(
                "UPDATE protected_account_requests SET $step = ?, ${step}_sub = ? WHERE id = ?",
                "a-$step",
                "s-$step",
                withdrawing,
            )
            assertThat(sub()).describedAs(step).isEqualTo("s-$step")
            db.sql("UPDATE protected_account_requests SET $step = ? WHERE id = ?", "b-$step", withdrawing)
            assertThat(sub()).describedAs(step).isNull()
        }
    }

    private fun protectedRequest(): RequestSpecification =
        given().header("Idempotency-Key", UUID.randomUUID().toString())

    private fun json(): RequestSpecification = protectedRequest().contentType(ContentType.JSON)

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
        const val FILER_SUBJECT = "0c9d1f5e-filer-subject"
    }
}
