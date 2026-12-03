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
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * Drives the protected-account flow through real HTTP (a reactive Panache repo needs the Vert.x
 * context only a request carries) and asserts rows and outbox events with plain JDBC — the only
 * way to prove a status change and its events commit together, and that two concurrent
 * establishments for one debtor cannot both miss each other.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.IsolatedProfile::class)
class ProtectedAccountApiIT {
    class IsolatedProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @Test
    @TestSecurity(user = "legal-multi", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "preferred_username", value = "legal-multi"), Claim(key = "sub", value = "legal-multi"),
        ],
    )
    fun `held request, notice, recorder cannot propose, maker cannot approve, three identities establish`() {
        val party = UUID.randomUUID()
        val account = seedAccount(party)
        val id = given().contentType(ContentType.JSON)
            .body(mapOf("partyId" to party, "requestedOn" to today.toString()))
            .post(PATH).then().statusCode(201)
            .extract().jsonPath().also { assertThat(it.getString("status")).isEqualTo("AWAITING_COURT_NOTICE") }
            .getString("id")
        val uuid = UUID.fromString(id)

        given().contentType(ContentType.JSON).body(mapOf("accountId" to account))
            .post("$PATH/$id/establish").then().statusCode(422)
        given().contentType(ContentType.JSON)
            .body(mapOf("reference" to "12 EXE 1/2026", "receivedOn" to today.toString(), "sourceMessageId" to "dm-1"))
            .post("$PATH/$id/court-notice").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getString("courtNoticeRecordedBy")).isEqualTo("legal-multi") }

        // The recorder of the notice may not propose against it.
        given().contentType(ContentType.JSON).body(mapOf("accountId" to account))
            .post("$PATH/$id/establish").then().statusCode(403)
        assertThat(status(id)).isEqualTo("READY")

        sql("UPDATE protected_account_requests SET court_notice_recorded_by = 'intake-x' WHERE id = ?", uuid)
        given().contentType(ContentType.JSON).body(mapOf("accountId" to account))
            .post("$PATH/$id/establish").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getString("status")).isEqualTo("PENDING_APPROVAL") }

        given().post("$PATH/$id/establish/approve").then().statusCode(403)
        assertThat(status(id)).isEqualTo("PENDING_APPROVAL")

        sql("UPDATE protected_account_requests SET proposed_by = 'legal-other' WHERE id = ?", uuid)
        given().post("$PATH/$id/establish/approve").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("ESTABLISHED")
                assertThat(it.getString("approvedBy")).isEqualTo("legal-multi")
                assertThat(it.getBoolean("enforcementExceptionApplied")).isFalse()
                assertThat(it.getString("duplicateOfAccountId")).isNull()
            }
        assertThat(outboxTypes(uuid)).containsExactlyInAnyOrder(
            "ProtectedAccountRequested",
            "ProtectedAccountCourtNoticeReceived",
            "ProtectedAccountEstablished",
        )
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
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
    fun `approval re-reads the account - late enforcement refuses, a court designation passes`() {
        val party = UUID.randomUUID()
        val account = seedAccount(party)
        val id = seedPending(party, account)
        sql("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", account)
        given().post("$PATH/$id/establish/approve").then().statusCode(422)
        assertThat(status(id.toString())).isEqualTo("PENDING_APPROVAL")
        assertThat(outboxTypes(id)).isEmpty()

        val designated = seedPending(party, seedAccount(party, status = "FROZEN"), designate = true)
        given().post("$PATH/$designated/establish/approve").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getBoolean("enforcementExceptionApplied")).isTrue() }
        assertThat(
            query(
                "SELECT payload FROM account_outbox WHERE aggregate_id = ? AND event_type = 'ProtectedAccountEstablished'",
                designated,
            ),
        )
            .contains("\"enforcementExceptionApplied\":true")
    }

    @Test
    @TestSecurity(user = "legal-approver", roles = [APPROVER])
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
    fun `two concurrent establishments for one debtor - both establish, exactly one is reported to the courts`() {
        val party = UUID.randomUUID()
        val ids = (1..2).map { seedPending(party, seedAccount(party)) }
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val codes = ids.map { id ->
            pool.submit<Int> {
                start.await()
                given().post("$PATH/$id/establish/approve").then().extract().statusCode()
            }
        }
        start.countDown()
        assertThat(codes.map { it.get(30, TimeUnit.SECONDS) }).containsOnly(200)
        pool.shutdown()

        ids.forEach { assertThat(status(it.toString())).isEqualTo("ESTABLISHED") }
        val flagged = ids.count {
            query("SELECT duplicate_of_account_id FROM protected_account_requests WHERE id = ?", it) !=
                null
        }
        assertThat(flagged).isEqualTo(1)
        assertThat(ids.sumOf { id -> outboxTypes(id).count { it == "ProtectedAccountDuplicateDetected" } }).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = [OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "preferred_username", value = "legal-officer"), Claim(key = "sub", value = "legal-officer"),
        ],
    )
    fun `foreign account is not found, a frozen account needs the court to designate it`() {
        val party = UUID.randomUUID()
        val id = readyRequest(party, designated = null)
        given().contentType(ContentType.JSON).body(mapOf("accountId" to seedAccount(UUID.randomUUID())))
            .post("$PATH/$id/establish").then().statusCode(404)

        val frozen = seedAccount(party, status = "FROZEN")
        given().contentType(ContentType.JSON).body(mapOf("accountId" to frozen))
            .post("$PATH/$id/establish").then().statusCode(422)
        assertThat(status(id)).isEqualTo("READY")

        val designatedId = readyRequest(party, designated = frozen)
        given().contentType(ContentType.JSON).body(mapOf("accountId" to frozen))
            .post("$PATH/$designatedId/establish").then().statusCode(200)
        assertThat(outboxTypes(UUID.fromString(id))).isEmpty()
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = [OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "preferred_username", value = "legal-officer"), Claim(key = "sub", value = "legal-officer"),
        ],
    )
    fun `an officer cannot record a court notice, approve, or create a request carrying one`() {
        given().contentType(ContentType.JSON)
            .body(mapOf("reference" to "r", "receivedOn" to today.toString(), "sourceMessageId" to "dm"))
            .post("$PATH/${UUID.randomUUID()}/court-notice").then().statusCode(403)
        given().contentType(ContentType.JSON)
            .body(
                mapOf(
                    "partyId" to UUID.randomUUID(),
                    "requestedOn" to today.toString(),
                    "courtNotice" to
                        mapOf("reference" to "r", "receivedOn" to today.toString(), "sourceMessageId" to "dm"),
                ),
            )
            .post(PATH).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = [OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "preferred_username", value = "legal-officer"), Claim(key = "sub", value = "legal-officer"),
        ],
    )
    fun `missing fields and a future request date are 400, an officer cannot approve`() {
        given().contentType(ContentType.JSON).body(mapOf("requestedOn" to today.toString()))
            .post(PATH).then().statusCode(400)
        given().contentType(ContentType.JSON)
            .body(mapOf("partyId" to UUID.randomUUID(), "requestedOn" to today.plusDays(3).toString()))
            .post(PATH).then().statusCode(400)
        given().post("$PATH/${UUID.randomUUID()}/establish/approve").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR", "ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "preferred_username", value = "operator"), Claim(key = "sub", value = "operator"),
        ],
    )
    fun `a generic operator or admin cannot request, propose or approve`() {
        given().contentType(ContentType.JSON)
            .body(mapOf("partyId" to UUID.randomUUID(), "requestedOn" to today.toString()))
            .post(PATH).then().statusCode(403)
        given().contentType(ContentType.JSON).body(mapOf("accountId" to UUID.randomUUID()))
            .post("$PATH/${UUID.randomUUID()}/establish").then().statusCode(403)
        given().post("$PATH/${UUID.randomUUID()}/establish/approve").then().statusCode(403)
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
        val id = UUID.randomUUID().let { p -> seedPending(p, seedAccount(p)) }
        given().post("$PATH/$id/establish/approve").then().statusCode(403)
        assertThat(status(id.toString())).isEqualTo("PENDING_APPROVAL")
    }

    private fun readyRequest(party: UUID, designated: UUID?): String = UUID.randomUUID().also { id ->
        sql(
            """
            INSERT INTO protected_account_requests (id, party_id, requested_on, due_by, operational_due_by, status,
                court_notice_reference, court_notice_received_on, court_notice_designated_account_id,
                court_notice_recorded_by, court_notice_source_message_id, created_at)
            VALUES (?, ?, ?, ?, ?, 'READY', 'ref', ?, ?, 'intake-x', 'dm-seed', now())
            """.trimIndent(),
            id,
            party,
            today,
            today.plusDays(9),
            today.plusDays(9),
            today,
            designated,
        )
    }.toString()

    private fun seedPending(party: UUID, account: UUID, designate: Boolean = false): UUID =
        UUID.randomUUID().also { id ->
            sql(
                """
            INSERT INTO protected_account_requests (id, party_id, requested_on, due_by, operational_due_by, status,
                court_notice_reference, court_notice_received_on, court_notice_designated_account_id,
                court_notice_recorded_by, court_notice_source_message_id, proposed_account_id, proposed_by, created_at)
            VALUES (?, ?, ?, ?, ?, 'PENDING_APPROVAL', 'ref', ?, ?, 'intake-x', 'dm-seed', ?, 'legal-maker', now())
                """.trimIndent(),
                id, party, today,
                today.plusDays(
                    9,
                ),
                today.plusDays(9), today, if (designate) account else null, account,
            )
        }

    private fun status(id: String): String? =
        query("SELECT status FROM protected_account_requests WHERE id = ?", UUID.fromString(id))

    private fun query(sqlText: String, id: UUID): String? = dataSource.connection.use { c ->
        c.prepareStatement(sqlText).use { s ->
            s.setObject(1, id)
            s.executeQuery().use { rs -> rs.takeIf { it.next() }?.getString(1) }
        }
    }

    private fun sql(sqlText: String, vararg args: Any?) {
        dataSource.connection.use { c ->
            c.prepareStatement(sqlText).use { s ->
                args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
                s.executeUpdate()
            }
        }
    }

    private fun outboxTypes(aggregate: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement("SELECT event_type FROM account_outbox WHERE aggregate_id = ?").use { s ->
            s.setObject(1, aggregate)
            s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    private fun seedAccount(party: UUID, status: String = "ACTIVE"): UUID {
        val id = UUID.randomUUID()
        val bban = "7777" + SEQ.incrementAndGet().toString().padStart(16, '0')
        val checksum = 98 - BigInteger("${bban}123500").mod(BigInteger.valueOf(97)).toInt()
        sql(
            """
            INSERT INTO accounts (id, account_number, account_type, party_id, product_id, currency_code, status,
                                  opened_at, terms_version)
            VALUES (?, ?, 'CURRENT', ?, ?, 'CZK', ?, now(), 'protected-fixture')
            """.trimIndent(),
            id,
            "CZ${checksum.toString().padStart(2, '0')}$bban",
            party,
            UUID.randomUUID(),
            status,
        )
        return id
    }

    private companion object {
        const val PATH = "/api/v1/protected-account-requests"
        const val OFFICER = "ROLE_LEGAL_OFFICER"
        const val INTAKE = "ROLE_LEGAL_INTAKE"
        const val APPROVER = "ROLE_LEGAL_APPROVER"
        val SEQ = AtomicLong(System.nanoTime() % 1_000_000_000L)
    }
}
