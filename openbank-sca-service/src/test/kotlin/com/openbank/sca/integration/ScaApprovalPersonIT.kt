// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.integration

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sca.it.PostgresRedisTestResource
import com.openbank.sca.it.ScaOpaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * The maker and the checker of an approval are compared as persons and as accounts (#15724), in the
 * store, in the table (V19) and over real HTTP with enforced four-eyes and the generated OPA bundle.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedisTestResource::class)
@QuarkusTestResource(ScaOpaTestResource::class, restrictToAnnotatedClass = true)
@TestProfile(ScaFourEyesProfile::class)
class ScaApprovalPersonIT {
    @Inject lateinit var store: ApprovalStore

    @Inject lateinit var dataSource: DataSource

    @Test
    fun `one person on two accounts can neither approve nor reject their own request`() {
        val id = pendingOf(PERSON)

        listOf(true, false).forEach { approve ->
            assertThatThrownBy { decide(id, "second-account", PERSON, approve) }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }
        assertThat(stored(id)).isEqualTo(Stored("PENDING", PERSON, null))

        assertThat(decide(id, "second-account", OTHER_PERSON)?.status).isEqualTo(ApprovalStatus.APPROVED)
        assertThat(runOnSafeVertxContext { store.markExecuted(id) }?.status).isEqualTo(ApprovalStatus.EXECUTED)
        assertThat(stored(id)).isEqualTo(Stored("EXECUTED", PERSON, OTHER_PERSON))
    }

    @Test
    fun `the maker's person is refused as such even when the approval is already decided`() {
        val id = pendingOf(PERSON)
        decide(id, CHECKER, OTHER_PERSON)

        listOf(true, false).forEach { approve ->
            assertThatThrownBy { decide(id, "second-account", PERSON, approve) }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }
        assertThatThrownBy { decide(id, "third-account", OTHER_PERSON) }
            .isInstanceOf(InvalidApprovalStateException::class.java)
        assertThat(stored(id)).isEqualTo(Stored("APPROVED", PERSON, OTHER_PERSON))
    }

    @Test
    fun `the maker's own account is refused whatever person the token names`() {
        val id = pendingOf(PERSON, maker = "own-account")

        listOf(OTHER_PERSON, null).forEach { person ->
            assertThatThrownBy { decide(id, "own-account", person) }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }
        assertThat(stored(id)).isEqualTo(Stored("PENDING", PERSON, null))
    }

    @Test
    fun `without a person on both sides the accounts are compared`() {
        val makerUnknown = pendingOf(null)
        val checkerUnknown = pendingOf(PERSON)
        val blank = pendingOf(" ")

        assertThat(decide(makerUnknown, CHECKER, PERSON)?.status).isEqualTo(ApprovalStatus.APPROVED)
        assertThat(decide(checkerUnknown, CHECKER, null)?.status).isEqualTo(ApprovalStatus.APPROVED)
        assertThat(decide(blank, CHECKER, " ")?.status).isEqualTo(ApprovalStatus.APPROVED)

        assertThat(stored(makerUnknown)).isEqualTo(Stored("APPROVED", null, PERSON))
        assertThat(stored(checkerUnknown)).isEqualTo(Stored("APPROVED", PERSON, null))
        assertThat(stored(blank)).isEqualTo(Stored("APPROVED", null, null))
    }

    @Test
    fun `the database itself refuses one person recorded on both sides`() {
        val id = pendingOf(PERSON)

        assertThatThrownBy { recordDecision(id, PERSON) }
            .isInstanceOfSatisfying(SQLException::class.java) {
                assertThat(it.sqlState).isEqualTo(CHECK_VIOLATION)
                assertThat(it.message).contains("ck_sca_operator_approvals_persons")
            }
        assertThat(recordDecision(id, OTHER_PERSON)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = CHECKER),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = CHECKER),
            Claim(key = "person_id", value = PERSON),
        ],
    )
    fun `over HTTP the checker's token decides which person is compared`() {
        val own = pendingOf(PERSON)
        val foreign = pendingOf(OTHER_PERSON)

        assertThat(approveOverHttp(own).statusCode).isEqualTo(403)
        assertThat(stored(own)).isEqualTo(Stored("PENDING", PERSON, null))

        val decided = approveOverHttp(foreign)
        assertThat(decided.statusCode).isEqualTo(200)
        assertThat(stored(foreign)).isEqualTo(Stored("APPROVED", OTHER_PERSON, PERSON))
        val detail = given().get("$APPROVALS/$foreign")
        assertThat(detail.statusCode).isEqualTo(200)
        assertThat(evidence(foreign)).hasSize(2)
        (evidence(foreign) + decided.body.asString() + detail.body.asString()).forEach {
            assertThat(it).doesNotContain(PERSON).doesNotContain(OTHER_PERSON)
        }
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = MAKER),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = PERSON),
        ],
    )
    fun `a parked revocation records the person of its maker and executes once another person approved it`() {
        val party = UUID.randomUUID()
        val device = seedDevice(party)
        val parked = revoke(party, device)
        assertThat(parked.statusCode).isEqualTo(202)
        val approval = parked.jsonPath().getString("approvalId")
        assertThat(stored(approval)).isEqualTo(Stored("PENDING", PERSON, null))

        assertThatThrownBy { decide(approval, CHECKER, PERSON) }
            .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        assertThat(revoke(party, device, approval).statusCode).isEqualTo(202)

        decide(approval, CHECKER, OTHER_PERSON)
        assertThat(revoke(party, device, approval).statusCode).isEqualTo(204)
        assertThat(stored(approval)).isEqualTo(Stored("EXECUTED", PERSON, OTHER_PERSON))
    }

    private data class Stored(val status: String, val makerPerson: String?, val checkerPerson: String?)

    /** A new maker account per request, so the pending limit per maker is never reached. */
    private fun pendingOf(person: String?, maker: String = "maker-${UUID.randomUUID()}"): String =
        runOnSafeVertxContext { store.createByPerson("device.revoke", null, maker, person) }.id

    private fun decide(id: String, checker: String, person: String?, approve: Boolean = true) =
        runOnSafeVertxContext { store.decideByPerson(id, checker, person, approve) }

    private fun approveOverHttp(id: String): Response =
        given().contentType("application/json").body(mapOf("approve" to true)).patch("$APPROVALS/$id")

    private fun revoke(party: UUID, device: UUID, approval: String? = null): Response {
        val request = given()
        approval?.let { request.header("X-Approval-Id", it) }
        return request.delete("/api/v1/sca/parties/$party/devices/$device")
    }

    private fun seedDevice(party: UUID): UUID = UUID.randomUUID().also { device ->
        val inserted = statement(
            "INSERT INTO sca_enrolled_devices (id, party_id, credential_id, public_key_spki, algorithm, created_at) " +
                "VALUES (?, ?, ?, 'test-public-key', 'ES256', now())",
        ) { query ->
            query.setObject(1, device)
            query.setObject(2, party)
            query.setString(3, "person-$device")
            query.executeUpdate()
        }
        assertThat(inserted).isEqualTo(1)
    }

    private fun stored(id: String): Stored = statement(
        "SELECT status, maker_person_id, decided_by_person_id FROM sca_operator_approvals WHERE id = ?",
    ) { query ->
        query.setObject(1, UUID.fromString(id))
        query.executeQuery().use { rows ->
            check(rows.next()) { "no approval $id" }
            Stored(rows.getString(1), rows.getString(2), rows.getString(3))
        }
    }

    private fun evidence(id: String): List<String> =
        statement("SELECT payload FROM sca_outbox WHERE aggregate_id = ? ORDER BY id") { query ->
            query.setObject(1, UUID.fromString(id))
            query.executeQuery().use { rows ->
                generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
            }
        }

    /** Writes a decision past the store, as only the table's own checks can refuse it. */
    private fun recordDecision(id: String, person: String): Int = statement(
        "UPDATE sca_operator_approvals SET status = 'APPROVED', decided_at = now(), " +
            "decided_by = 'direct-writer', decided_by_person_id = ? WHERE id = ?",
    ) { query ->
        query.setString(1, person)
        query.setObject(2, UUID.fromString(id))
        query.executeUpdate()
    }

    private fun <T> statement(sql: String, block: (PreparedStatement) -> T): T =
        dataSource.connection.use { connection -> connection.prepareStatement(sql).use(block) }

    private companion object {
        const val APPROVALS = "/api/v1/sca/approvals"
        const val MAKER = "sca-person-maker"
        const val CHECKER = "sca-person-checker"
        const val PERSON = "person-one"
        const val OTHER_PERSON = "person-two"
        const val CHECK_VIOLATION = "23514"
    }
}
