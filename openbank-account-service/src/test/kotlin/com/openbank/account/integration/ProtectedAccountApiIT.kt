// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.CourtNoticeVerificationPort
import com.openbank.account.application.port.out.CourtNoticeVerificationResult
import com.openbank.account.application.port.out.DirectoryPage
import com.openbank.account.application.port.out.DirectoryParty
import com.openbank.account.application.port.out.PartyDirectoryPort
import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/** party-service directory: every debtor is "Jan Dlužník" except [MISMATCH_PARTY]. Literals only. */
@Alternative
@ApplicationScoped
class StubPartyDirectory : PartyDirectoryPort {
    override suspend fun find(partyId: UUID): DirectoryParty = DirectoryParty(
        partyId,
        "INDIVIDUAL",
        "ACTIVE",
        if (partyId ==
            MISMATCH_PARTY
        ) {
            "Someone Else"
        } else {
            "Jan  dlužník"
        },
    )

    override suspend fun listActive(page: Int, size: Int) = DirectoryPage(emptyList(), hasMore = false)

    companion object {
        val MISMATCH_PARTY: UUID = UUID.fromString("00000000-3333-0000-0000-0000000000ee")
    }
}

const val TEST_EVIDENCE_VERSION = "v1:0000000000000000000000000000000000000000000000000000000000000000"
const val OTHER_EVIDENCE_VERSION = "v1:1111111111111111111111111111111111111111111111111111111111111111"

@Alternative
@ApplicationScoped
class VerifiedCourtNotice : CourtNoticeVerificationPort {
    @Volatile
    var result: NoticeVerification = NoticeVerification.VERIFIED

    @Volatile
    var evidenceVersion: String? = TEST_EVIDENCE_VERSION

    override suspend fun verify(sourceMessageId: String, courtReference: String, debtorPartyId: UUID) =
        CourtNoticeVerificationResult(result, evidenceVersion)
}

/**
 * Drives the protected-account flow through real HTTP (a reactive Panache repo needs the Vert.x
 * context only a request carries) and asserts rows, the newly opened account and outbox events
 * with plain JDBC. The production verification requirement stays ON; a deterministic test
 * alternative supplies the verified legal-process result. [ProtectedAccountVerifiedNoticeIT]
 * holds the unverified negative control.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.Profile::class)
class ProtectedAccountApiIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.require-verified-notice" to "true",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> =
            mutableSetOf(StubPartyDirectory::class.java, VerifiedCourtNotice::class.java)

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var courtNotices: VerifiedCourtNotice

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @BeforeEach
    fun resetCourtNoticeVerification() {
        courtNotices.result = NoticeVerification.VERIFIED
        courtNotices.evidenceVersion = TEST_EVIDENCE_VERSION
    }

    @Test
    @TestSecurity(user = "legal-multi", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "legal-multi"), Claim(key = "sub", value = "legal-multi"),
        ],
    )
    fun `full lifecycle - three identities, reject then re-propose, approve opens a new account`() {
        val party = UUID.randomUUID()
        val id = json().body(requestBody(party)).post(PATH).then().statusCode(201)
            .extract().jsonPath().also { assertThat(it.getString("status")).isEqualTo("AWAITING_COURT_NOTICE") }
            .getString("id")
        val uuid = UUID.fromString(id)

        protectedRequest().post("$PATH/$id/proposal").then().statusCode(422)
        json().body(noticeBody()).post("$PATH/$id/court-notice").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("courtNoticeRecordedBy")).isEqualTo("legal-multi")
                assertThat(it.getString("courtNoticeVerification")).isEqualTo("VERIFIED")
                assertThat(it.getString("courtNoticeEnforcedAccount")).isEqualTo("456/0300")
            }

        protectedRequest().post("$PATH/$id/proposal").then().statusCode(403) // recorder may not propose
        db.sql(
            "UPDATE protected_account_requests SET court_notice_recorded_by = 'intake-x', " +
                "court_notice_recorded_by_sub = 'intake-x' WHERE id = ?",
            uuid,
        )
        protectedRequest().post("$PATH/$id/proposal").then().statusCode(200)
        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(403) // maker may not approve
        json().body(mapOf("reason" to "x")).post("$PATH/$id/proposal/reject").then().statusCode(403)
        assertThat(db.status(uuid)).isEqualTo("PENDING_APPROVAL")

        db.sql(
            "UPDATE protected_account_requests SET proposed_by = 'legal-other', " +
                "proposed_by_sub = 'legal-other' WHERE id = ?",
            uuid,
        )
        json().body(mapOf("reason" to "identity documents incomplete")).post("$PATH/$id/proposal/reject")
            .then().statusCode(200).extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("READY")
                assertThat(it.getString("lastRejectionReason")).isEqualTo("identity documents incomplete")
            }

        protectedRequest().post("$PATH/$id/proposal").then().statusCode(200)
        db.sql(
            "UPDATE protected_account_requests SET proposed_by = 'legal-other', " +
                "proposed_by_sub = 'legal-other' WHERE id = ?",
            uuid,
        )
        val done = protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200).extract().jsonPath()
        assertThat(done.getString("status")).isEqualTo("ESTABLISHED")
        assertThat(done.getString("approvedBy")).isEqualTo("legal-multi")
        val account = UUID.fromString(done.getString("accountId"))
        assertThat(done.getString("openedAccountId")).isEqualTo(account.toString())
        assertThat(db.query("SELECT party_id FROM accounts WHERE id = ?", account)).isEqualTo(party.toString())
        assertThat(db.query("SELECT product_id FROM accounts WHERE id = ?", account)).isEqualTo(PRODUCT)
        assertThat(db.outboxTypes(uuid)).containsExactlyInAnyOrder(
            "ProtectedAccountRequested",
            "ProtectedAccountCourtNoticeReceived",
            "ProtectedAccountProposalRejected",
            "ProtectedAccountEstablished",
        )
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
    fun `approval rechecks evidence which changed from verified to unverified after intake`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        courtNotices.result = NoticeVerification.UNVERIFIED

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(409)

        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("0")
    }

    @Test
    @TestSecurity(user = "legal-recovery", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-recovery"),
            Claim(key = "sub", value = "legal-recovery"),
        ],
    )
    fun `a transient verification outage is retryable after legal process recovers`() {
        val party = UUID.randomUUID()
        val id = json().body(requestBody(party)).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        val notice = noticeBody()
        courtNotices.result = NoticeVerification.UNVERIFIED
        json().body(notice).post("$PATH/$id/court-notice").then().statusCode(200)
            .body("status", org.hamcrest.Matchers.equalTo("READY"))
        json().body(notice).post("$PATH/$id/court-notice").then().statusCode(422)

        courtNotices.result = NoticeVerification.VERIFIED
        json().body(notice).post("$PATH/$id/court-notice").then().statusCode(200)
            .body("courtNoticeVerification", org.hamcrest.Matchers.equalTo("VERIFIED"))
        db.sql(
            "UPDATE protected_account_requests SET court_notice_recorded_by = 'intake-other', " +
                "court_notice_recorded_by_sub = 'intake-other' WHERE id = ?",
            UUID.fromString(id),
        )
        protectedRequest().post("$PATH/$id/proposal").then().statusCode(200)
        db.sql(
            "UPDATE protected_account_requests SET proposed_by = 'legal-other', " +
                "proposed_by_sub = 'legal-other' WHERE id = ?",
            UUID.fromString(id),
        )
        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200)
            .body("status", org.hamcrest.Matchers.equalTo("ESTABLISHED"))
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
    fun `an interrupted opening cannot resume after legal evidence becomes unverified`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        db.sql(
            "UPDATE protected_account_requests SET status = 'OPENING', approved_by = 'legal-approver', " +
                "approved_by_sub = 'legal-approver' WHERE id = ?",
            id,
        )
        courtNotices.result = NoticeVerification.UNVERIFIED

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(409)

        assertThat(db.status(id)).isEqualTo("OPENING")
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("0")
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
    fun `resume refuses a corrected evidence version even when an account id is already stored`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        val opened = db.seedAccount(party)
        db.sql(
            "UPDATE protected_account_requests SET status = 'OPENING', approved_by = 'legal-approver', " +
                "approved_by_sub = 'legal-approver', " +
                "opened_account_id = ? WHERE id = ?",
            opened,
            id,
        )
        courtNotices.evidenceVersion = OTHER_EVIDENCE_VERSION

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(409)

        assertThat(db.status(id)).isEqualTo("OPENING")
        assertThat(db.query("SELECT account_id FROM protected_account_requests WHERE id = ?", id)).isNull()
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("1")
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
    fun `resume refuses verified evidence without a version`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        db.sql(
            "UPDATE protected_account_requests SET status = 'OPENING', approved_by = 'legal-approver', " +
                "approved_by_sub = 'legal-approver', " +
                "court_notice_approval_evidence_version = NULL WHERE id = ?",
            id,
        )

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(409)

        assertThat(db.status(id)).isEqualTo("OPENING")
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("0")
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
    fun `resume with the unchanged evidence version completes only the stored account`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        val opened = db.seedAccount(party)
        db.sql(
            "UPDATE protected_account_requests SET status = 'OPENING', approved_by = 'legal-approver', " +
                "approved_by_sub = 'legal-approver', " +
                "opened_account_id = ? WHERE id = ?",
            opened,
            id,
        )

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200)

        assertThat(db.status(id)).isEqualTo("ESTABLISHED")
        assertThat(db.query("SELECT account_id FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo(opened.toString())
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("1")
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
    fun `a duplicate approval callback returns the established account without opening another`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)

        val first = protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200).extract().jsonPath()
        val replay = protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200).extract().jsonPath()

        assertThat(replay.getString("status")).isEqualTo("ESTABLISHED")
        assertThat(replay.getString("accountId")).isEqualTo(first.getString("accountId"))
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("1")
        assertThat(db.outboxTypes(id).count { it == "ProtectedAccountEstablished" }).isEqualTo(1)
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
    fun `a duplicate approval callback refuses corrected evidence without opening another account`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(200)
        courtNotices.evidenceVersion = OTHER_EVIDENCE_VERSION

        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(409)

        assertThat(db.status(id)).isEqualTo("ESTABLISHED")
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("1")
        assertThat(db.outboxTypes(id).count { it == "ProtectedAccountEstablished" }).isEqualTo(1)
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
    fun `two concurrent openings for one debtor - both open, exactly one is reported to the courts`() {
        val party = UUID.randomUUID()
        val ids = (1..2).map { db.seedPending(party, today) }
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val codes = ids.map { id ->
            pool.submit<Int> {
                start.await()
                protectedRequest().post("$PATH/$id/proposal/approve").then().extract().statusCode()
            }
        }
        start.countDown()
        assertThat(codes.map { it.get(60, TimeUnit.SECONDS) }).containsOnly(200)
        pool.shutdown()

        ids.forEach { assertThat(db.status(it)).isEqualTo("ESTABLISHED") }
        val flagged = ids.count {
            db.query("SELECT duplicate_of_account_id FROM protected_account_requests WHERE id = ?", it) != null
        }
        assertThat(flagged).isEqualTo(1)
        assertThat(
            ids.sumOf { id ->
                db.outboxTypes(id).count { it == "ProtectedAccountDuplicateDetected" }
            },
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(
                key = "preferred_username",
                value = "legal-approver",
            ), Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `withdrawal is confirmed by a second identity only, and a pending one freezes approval`() {
        val own = db.seedPending(UUID.randomUUID(), today, withdrawalBy = "legal-approver")
        protectedRequest().post("$PATH/$own/withdrawal/confirm").then().statusCode(403)
        val other = db.seedPending(UUID.randomUUID(), today, withdrawalBy = "intake-z")
        protectedRequest().post("$PATH/$other/proposal/approve").then().statusCode(422)
        protectedRequest().post("$PATH/$other/withdrawal/confirm").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("WITHDRAWN")
                assertThat(it.getString("withdrawalConfirmedBy")).isEqualTo("legal-approver")
                assertThat(it.getString("withdrawalDocumentReference")).isEqualTo("doc-9")
            }
        assertThat(db.outboxTypes(other)).containsExactly("ProtectedAccountRequestWithdrawn")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(
                key = "preferred_username",
                value = "legal-approver",
            ), Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `a pre-seeded idempotency key pointing at another party's account is refused, nothing recorded`() {
        val id = db.seedPending(UUID.randomUUID(), today)
        val foreign = db.seedAccount(UUID.randomUUID())
        db.sql(
            "INSERT INTO account_idempotency (idempotency_key, account_id, created_at) VALUES (?, ?, now())",
            "protected-account:$id",
            foreign,
        )
        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(422)
        assertThat(db.status(id)).isEqualTo("OPENING")
        assertThat(db.query("SELECT opened_account_id FROM protected_account_requests WHERE id = ?", id)).isNull()
        assertThat(db.outboxTypes(id)).isEmpty()
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(
                key = "preferred_username",
                value = "legal-approver",
            ), Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `a debtor whose name does not match the party directory is not opened`() {
        val id = db.seedPending(StubPartyDirectory.MISMATCH_PARTY, today)
        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(422)
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", StubPartyDirectory.MISMATCH_PARTY))
            .isEqualTo("0")
    }

    @Test
    @TestSecurity(user = "legal-intake", roles = [INTAKE])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "legal-intake"), Claim(key = "sub", value = "legal-intake"),
        ],
    )
    fun `one court message backs one request only`() {
        val message = "dm-${UUID.randomUUID()}"
        val first = json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        val second = json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        json().body(noticeBody(message)).post("$PATH/$first/court-notice").then().statusCode(200)
        json().body(noticeBody(message)).post("$PATH/$second/court-notice").then().statusCode(422)
        assertThat(db.status(UUID.fromString(second))).isEqualTo("AWAITING_COURT_NOTICE")
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = [OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "legal-officer"), Claim(key = "sub", value = "legal-officer"),
        ],
    )
    fun `an officer records a withdrawal but never a court notice, and decides nothing`() {
        json().body(noticeBody()).post("$PATH/${UUID.randomUUID()}/court-notice").then().statusCode(403)
        json().body(requestBody(UUID.randomUUID()) + ("courtNotice" to noticeBody())).post(PATH).then().statusCode(403)
        protectedRequest().post("$PATH/${UUID.randomUUID()}/proposal/approve").then().statusCode(403)

        val id = json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        json().body(mapOf("reason" to "no document")).post("$PATH/$id/withdrawal").then().statusCode(400)
        json().body(mapOf("reason" to "debtor withdrew at the branch", "documentReference" to "doc-1"))
            .post("$PATH/$id/withdrawal").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("AWAITING_COURT_NOTICE")
                assertThat(it.getBoolean("withdrawalPending")).isTrue()
            }
        protectedRequest().post("$PATH/$id/withdrawal/confirm").then().statusCode(403)
        assertThat(db.status(UUID.fromString(id))).isEqualTo("AWAITING_COURT_NOTICE")
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = [OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "legal-officer"), Claim(key = "sub", value = "legal-officer"),
        ],
    )
    fun `missing fields, no declaration and a future request date are 400`() {
        json().body(mapOf("requestedOn" to today.toString())).post(PATH).then().statusCode(400)
        json().body(requestBody(UUID.randomUUID()) + ("declaredNoOtherProtectedAccount" to false)).post(PATH)
            .then().statusCode(400)
        json().body(requestBody(UUID.randomUUID()) + ("requestedOn" to today.plusDays(3).toString())).post(PATH)
            .then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = [OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "legal-officer"), Claim(key = "sub", value = "legal-officer"),
        ],
    )
    fun `a debtor with several accounts must name the enforced one, and it must be the debtor's own`() {
        val party = UUID.randomUUID()
        val first = db.seedAccount(party)
        db.seedAccount(party)
        json().body(requestBody(party)).post(PATH).then().statusCode(400)
        json().body(requestBody(party) + ("enforcedAccountId" to db.seedAccount(UUID.randomUUID()))).post(PATH)
            .then().statusCode(404)
        json().body(requestBody(party) + ("enforcedAccountId" to first)).post(PATH).then().statusCode(201)
            .extract().jsonPath().also { assertThat(it.getString("enforcedAccountId")).isEqualTo(first.toString()) }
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

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "admin"), Claim(key = "sub", value = "admin"),
        ],
    )
    fun `an admin cannot request, propose, decide or withdraw`() {
        // Front-line operators may file and withdraw (ProtectedAccountFrontlineIT); admin may not.
        // ...and cannot pre-occupy the protected-account opening key namespace either.
        given().contentType(ContentType.JSON).header("Idempotency-Key", "protected-account:${UUID.randomUUID()}")
            .body(
                mapOf(
                    "partyId" to UUID.randomUUID(),
                    "productId" to PRODUCT,
                    "accountType" to "CURRENT",
                    "currencyCode" to "CZK",
                    "legalName" to "X",
                ),
            )
            .post("/api/v1/accounts").then().statusCode(400)
        json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(403)
        protectedRequest().post("$PATH/${UUID.randomUUID()}/proposal").then().statusCode(403)
        protectedRequest().post("$PATH/${UUID.randomUUID()}/proposal/approve").then().statusCode(403)
        json().body(mapOf("reason" to "r", "documentReference" to "d")).post("$PATH/${UUID.randomUUID()}/withdrawal")
            .then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-services",
            ), Claim(
                key = "preferred_username",
                value = "service-account-openbank-services",
            ), Claim(key = "sub", value = "sa"),
        ],
    )
    fun `a machine principal holding the approver role is refused`() {
        val id = db.seedPending(UUID.randomUUID(), today)
        protectedRequest().get("$PATH/$id").then().statusCode(403)
        protectedRequest().post("$PATH/$id/proposal/approve").then().statusCode(403)
        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
    }

    @Test
    @TestSecurity(user = "legal-intake-idempotency", roles = [INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-intake-idempotency"),
            Claim(key = "sub", value = "legal-intake-idempotency"),
        ],
    )
    fun `identical protected-account request replays while changed input is refused`() {
        val key = UUID.randomUUID().toString()
        val form = requestBody(UUID.randomUUID())
        fun submit(body: Map<String, Any>) =
            protectedRequest(key).contentType(ContentType.JSON).body(body).post(PATH).then()
        given().contentType(ContentType.JSON).body(form).post(PATH).then().statusCode(400)
        val id = submit(form).statusCode(201).extract().jsonPath().getString("id")
        val replay = submit(form).statusCode(201).header("X-Idempotency-Replayed", "true").extract().jsonPath()
        assertThat(replay.getString("id")).isEqualTo(id)
        submit(requestBody(UUID.randomUUID())).statusCode(409)
    }

    private fun json(): RequestSpecification = protectedRequest().contentType(ContentType.JSON)

    private fun requestBody(party: UUID): Map<String, Any> = mapOf(
        "partyId" to party,
        "debtorLegalName" to "Jan Dlužník",
        "declaredNoOtherProtectedAccount" to true,
        "requestedOn" to today.toString(),
    )

    private fun noticeBody(message: String = "dm-${UUID.randomUUID()}") = mapOf(
        "reference" to "12 EXE 1/2026",
        "receivedOn" to today.toString(),
        "payerAccount" to "123/0100",
        "enforcedAccount" to "456/0300",
        "sourceMessageId" to message,
    )

    companion object {
        const val PATH = "/api/v1/protected-account-requests"
        const val INTAKE = "ROLE_LEGAL_INTAKE"
        const val OFFICER = "ROLE_LEGAL_OFFICER"
        const val APPROVER = "ROLE_LEGAL_APPROVER"
        const val UI = "openbank-admin-ui"
        const val PRODUCT = "00000000-2222-0000-0000-0000000000a1"
    }
}

/** Production setting: an UNVERIFIED court notice can never be approved. */
@QuarkusTest
@TestProfile(ProtectedAccountVerifiedNoticeIT.Profile::class)
class ProtectedAccountVerifiedNoticeIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = emptyMap<String, String>()

        override fun getEnabledAlternatives(): MutableSet<Class<*>> =
            mutableSetOf(StubPartyDirectory::class.java, VerifiedCourtNotice::class.java)

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_verified_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var courtNotices: VerifiedCourtNotice

    @Test
    @TestSecurity(user = "legal-approver", roles = [ProtectedAccountApiIT.APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(
                key = "preferred_username",
                value = "legal-approver",
            ), Claim(key = "sub", value = "legal-approver"),
        ],
    )
    fun `an unverified notice is refused with 409 and nothing is opened`() {
        courtNotices.result = NoticeVerification.UNVERIFIED
        courtNotices.evidenceVersion = null
        val db = ProtectedAccountDb(dataSource)
        val party = UUID.randomUUID()
        val id = db.seedPending(party, LocalDate.now(ZoneId.of("Europe/Prague")), verification = "UNVERIFIED")
        protectedRequest().post("${ProtectedAccountApiIT.PATH}/$id/proposal/approve").then().statusCode(409)
        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("0")
    }
}

/** Plain-JDBC fixtures and probes, shared by both protected-account IT classes. */
class ProtectedAccountDb(private val dataSource: DataSource) {
    fun seedPending(
        party: UUID,
        today: LocalDate,
        verification: String = "VERIFIED",
        withdrawalBy: String? = null,
    ): UUID = UUID.randomUUID().also { id ->
        sql(
            """
            INSERT INTO protected_account_requests (id, party_id, debtor_legal_name, declared_no_other_protected_account,
                requested_on, due_by, operational_due_by, status, court_notice_reference, court_notice_received_on,
                court_notice_payer_account, court_notice_enforced_account, court_notice_recorded_by,
                court_notice_source_message_id, court_notice_verification, court_notice_approval_evidence_version,
                proposed_by, withdrawal_requested_by, withdrawal_reason, withdrawal_document_ref, withdrawal_requested_at,
                court_notice_recorded_by_sub, proposed_by_sub, withdrawal_requested_by_sub, created_at)
            VALUES (?, ?, 'Jan Dlužník', true, ?, ?, ?, 'PENDING_APPROVAL', 'ref', ?, '123/0100', '456/0300',
                'intake-x', ?, ?, ?, 'legal-maker', ?, ?, ?, ?, 'intake-x', 'legal-maker', ?, now())
            """.trimIndent(),
            id, party, today, today.plusDays(9), today.plusDays(9), today, "dm-${UUID.randomUUID()}", verification,
            TEST_EVIDENCE_VERSION, withdrawalBy, withdrawalBy?.let { "debtor withdrew" }, withdrawalBy?.let { "doc-9" },
            withdrawalBy?.let { Timestamp(System.currentTimeMillis()) }, withdrawalBy,
        )
    }

    fun seedAccount(party: UUID): UUID {
        val id = UUID.randomUUID()
        val bban = "7777" + SEQ.incrementAndGet().toString().padStart(16, '0')
        val checksum = 98 - BigInteger("${bban}123500").mod(BigInteger.valueOf(97)).toInt()
        sql(
            """
            INSERT INTO accounts (id, account_number, account_type, party_id, product_id, currency_code, status,
                                  opened_at, terms_version)
            VALUES (?, ?, 'CURRENT', ?, ?, 'CZK', 'ACTIVE', now(), 'protected-fixture')
            """.trimIndent(),
            id,
            "CZ${checksum.toString().padStart(2, '0')}$bban",
            party,
            UUID.randomUUID(),
        )
        return id
    }

    fun status(id: UUID): String? = query("SELECT status FROM protected_account_requests WHERE id = ?", id)

    fun query(sqlText: String, id: UUID): String? = dataSource.connection.use { c ->
        c.prepareStatement(sqlText).use { s ->
            s.setObject(1, id)
            s.executeQuery().use { rs -> rs.takeIf { it.next() }?.getString(1) }
        }
    }

    fun sql(sqlText: String, vararg args: Any?) {
        dataSource.connection.use { c ->
            c.prepareStatement(sqlText).use { s ->
                args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
                s.executeUpdate()
            }
        }
    }

    fun outboxTypes(aggregate: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement("SELECT event_type FROM account_outbox WHERE aggregate_id = ?").use { s ->
            s.setObject(1, aggregate)
            s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    /** PostgreSQL may report a row-lock wait as a transactionid wait; the blocker lock identifies it. */
    fun confirmationLockWaitRelation(blockerPid: Int): String? = dataSource.connection.use { c ->
        c.prepareStatement(
            """
            SELECT COALESCE(relation.relname, 'protected_account_requests')
            FROM pg_stat_activity activity
            JOIN pg_locks waiting ON waiting.pid = activity.pid AND NOT waiting.granted
            LEFT JOIN pg_class relation ON relation.oid = waiting.relation
            WHERE activity.state = 'active' AND activity.wait_event_type = 'Lock'
              AND pg_blocking_pids(activity.pid) @> ARRAY[?]::integer[]
              AND (
                  relation.relname = 'protected_account_requests'
                  OR (
                      waiting.locktype = 'transactionid'
                      AND EXISTS (
                          SELECT 1 FROM pg_locks blocker
                          WHERE blocker.pid = ? AND blocker.locktype = 'transactionid'
                            AND blocker.granted AND blocker.transactionid = waiting.transactionid
                      )
                  )
              )
            LIMIT 1
            """.trimIndent(),
        ).use { s ->
            s.setInt(1, blockerPid)
            s.setInt(2, blockerPid)
            s.executeQuery().use { rs -> rs.takeIf { it.next() }?.getString(1) }
        }
    }

    fun lockWaitDiagnostics(): String = dataSource.connection.use { c ->
        c.createStatement().use { s ->
            s.executeQuery(
                "SELECT pid, state, wait_event_type, wait_event, pg_blocking_pids(pid), left(query, 160) " +
                    "FROM pg_stat_activity WHERE datname = current_database() ORDER BY pid",
            ).use { rs ->
                buildList {
                    while (rs.next()) {
                        add((1..6).joinToString("|") { rs.getString(it) ?: "null" })
                    }
                }.joinToString("; ")
            }
        }
    }

    private companion object {
        val SEQ = AtomicLong(System.nanoTime() % 1_000_000_000L)
    }
}

private fun protectedRequest(key: String = UUID.randomUUID().toString()): RequestSpecification =
    given().header("Idempotency-Key", key)
