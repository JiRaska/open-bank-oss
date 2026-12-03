// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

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
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Drives the protected-account flow through real HTTP (a reactive Panache repo needs the Vert.x
 * context only a request carries) and asserts rows, the newly opened account and outbox events
 * with plain JDBC. Notice verification is switched OFF in this profile (the data-box store is not
 * on main); [ProtectedAccountVerifiedNoticeIT] holds the production setting.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.Profile::class)
class ProtectedAccountApiIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.product-id" to PRODUCT,
            "openbank.protected-account.require-verified-notice" to "false",
        )

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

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

        given().post("$PATH/$id/proposal").then().statusCode(422)
        json().body(noticeBody()).post("$PATH/$id/court-notice").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("courtNoticeRecordedBy")).isEqualTo("legal-multi")
                assertThat(it.getString("courtNoticeVerification")).isEqualTo("UNVERIFIED")
                assertThat(it.getString("courtNoticeEnforcedAccount")).isEqualTo("456/0300")
            }

        given().post("$PATH/$id/proposal").then().statusCode(403) // recorder may not propose
        db.sql("UPDATE protected_account_requests SET court_notice_recorded_by = 'intake-x' WHERE id = ?", uuid)
        given().post("$PATH/$id/proposal").then().statusCode(200)
        given().post("$PATH/$id/proposal/approve").then().statusCode(403) // maker may not approve
        json().body(mapOf("reason" to "x")).post("$PATH/$id/proposal/reject").then().statusCode(403)
        assertThat(db.status(uuid)).isEqualTo("PENDING_APPROVAL")

        db.sql("UPDATE protected_account_requests SET proposed_by = 'legal-other' WHERE id = ?", uuid)
        json().body(mapOf("reason" to "identity documents incomplete")).post("$PATH/$id/proposal/reject")
            .then().statusCode(200).extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("READY")
                assertThat(it.getString("lastRejectionReason")).isEqualTo("identity documents incomplete")
            }

        given().post("$PATH/$id/proposal").then().statusCode(200)
        db.sql("UPDATE protected_account_requests SET proposed_by = 'legal-other' WHERE id = ?", uuid)
        val done = given().post("$PATH/$id/proposal/approve").then().statusCode(200).extract().jsonPath()
        assertThat(done.getString("status")).isEqualTo("ESTABLISHED")
        assertThat(done.getString("approvedBy")).isEqualTo("legal-multi")
        val account = UUID.fromString(done.getString("accountId"))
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
            Claim(
                key = "azp",
                value = UI,
            ), Claim(
                key = "preferred_username",
                value = "legal-approver",
            ), Claim(key = "sub", value = "legal-approver"),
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
                given().post("$PATH/$id/proposal/approve").then().extract().statusCode()
            }
        }
        start.countDown()
        assertThat(codes.map { it.get(60, TimeUnit.SECONDS) }).containsOnly(200)
        pool.shutdown()

        ids.forEach { assertThat(db.status(it)).isEqualTo("ESTABLISHED") }
        assertThat(
            ids.count {
                db.query("SELECT duplicate_of_account_id FROM protected_account_requests WHERE id = ?", it) !=
                    null
            },
        )
            .isEqualTo(1)
        assertThat(
            ids.sumOf { id ->
                db.outboxTypes(id).count { it == "ProtectedAccountDuplicateDetected" }
            },
        ).isEqualTo(1)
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
    fun `an officer records a withdrawal but never a court notice, and cannot decide`() {
        json().body(noticeBody()).post("$PATH/${UUID.randomUUID()}/court-notice").then().statusCode(403)
        json().body(requestBody(UUID.randomUUID()) + ("courtNotice" to noticeBody())).post(PATH).then().statusCode(403)
        given().post("$PATH/${UUID.randomUUID()}/proposal/approve").then().statusCode(403)

        val id = json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(201)
            .extract().jsonPath().getString("id")
        json().body(
            mapOf("reason" to "debtor withdrew at the branch"),
        ).post("$PATH/$id/withdraw").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("WITHDRAWN")
                assertThat(it.getString("withdrawnBy")).isEqualTo("legal-officer")
            }
        given().post("$PATH/$id/proposal").then().statusCode(422)
        json().body(mapOf("reason" to "again")).post("$PATH/$id/withdraw").then().statusCode(422)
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
        json().body(
            requestBody(UUID.randomUUID()) + ("declaredNoOtherProtectedAccount" to false),
        ).post(PATH).then().statusCode(400)
        json().body(
            requestBody(UUID.randomUUID()) + ("requestedOn" to today.plusDays(3).toString()),
        ).post(PATH).then().statusCode(400)
        json().body(mapOf<String, String>()).post("$PATH/${UUID.randomUUID()}/withdraw").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR", "ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = UI,
            ), Claim(key = "preferred_username", value = "operator"), Claim(key = "sub", value = "operator"),
        ],
    )
    fun `a generic operator or admin cannot request, propose, decide or withdraw`() {
        json().body(requestBody(UUID.randomUUID())).post(PATH).then().statusCode(403)
        given().post("$PATH/${UUID.randomUUID()}/proposal").then().statusCode(403)
        given().post("$PATH/${UUID.randomUUID()}/proposal/approve").then().statusCode(403)
        json().body(mapOf("reason" to "r")).post("$PATH/${UUID.randomUUID()}/withdraw").then().statusCode(403)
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
        given().post("$PATH/$id/proposal/approve").then().statusCode(403)
        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
    }

    private fun json(): RequestSpecification = given().contentType(ContentType.JSON)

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
        "sourceMessageId" to "dm-1",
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

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.product-id" to ProtectedAccountApiIT.PRODUCT,
        )

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_verified_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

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
        val db = ProtectedAccountDb(dataSource)
        val party = UUID.randomUUID()
        val id = db.seedPending(party, LocalDate.now(ZoneId.of("Europe/Prague")), verification = "UNVERIFIED")
        given().post("${ProtectedAccountApiIT.PATH}/$id/proposal/approve").then().statusCode(409)
        assertThat(db.status(id)).isEqualTo("PENDING_APPROVAL")
        assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("0")
    }
}

/** Plain-JDBC fixtures and probes, shared by both protected-account IT classes. */
class ProtectedAccountDb(private val dataSource: DataSource) {
    fun seedPending(party: UUID, today: LocalDate, verification: String = "VERIFIED"): UUID =
        UUID.randomUUID().also { id ->
            sql(
                """
            INSERT INTO protected_account_requests (id, party_id, debtor_legal_name, declared_no_other_protected_account,
                requested_on, due_by, operational_due_by, status, court_notice_reference, court_notice_received_on,
                court_notice_payer_account, court_notice_enforced_account, court_notice_recorded_by,
                court_notice_source_message_id, court_notice_verification, proposed_by, created_at)
            VALUES (?, ?, 'Jan Dlužník', true, ?, ?, ?, 'PENDING_APPROVAL', 'ref', ?, '123/0100', '456/0300',
                'intake-x', 'dm-seed', ?, 'legal-maker', now())
                """.trimIndent(),
                id,
                party,
                today,
                today.plusDays(9),
                today.plusDays(9),
                today,
                verification,
            )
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
}
