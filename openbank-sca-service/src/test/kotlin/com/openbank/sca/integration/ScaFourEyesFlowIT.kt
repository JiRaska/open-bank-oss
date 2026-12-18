// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.integration

import com.openbank.sca.it.PostgresRedisTestResource
import com.openbank.sca.it.ScaOpaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

/**
 * Enforced OPA (the generated deployment bundle), Redis-free durable approvals in PostgreSQL and
 * real HTTP.
 *
 * Ordered identities drive one real maker/checker journey.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedisTestResource::class)
@QuarkusTestResource(ScaOpaTestResource::class, restrictToAnnotatedClass = true)
@TestProfile(ScaFourEyesProfile::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ScaFourEyesFlowIT {
    @Inject lateinit var dataSource: DataSource

    @Test
    @Order(1)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `a maker must obtain approval before revoking a credential`() {
        seedDevices()
        approvalId = given().delete(path(firstDevice)).then().statusCode(202)
            .body("status", equalTo("PENDING_APPROVAL")).extract().path("approvalId")
        assertThat(approvalId).isNotBlank()
        assertThat(revoked(firstDevice)).isFalse()
        assertThat(revoked(secondDevice)).isFalse()
    }

    @Test
    @Order(2)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `the maker cannot approve their own revocation`() {
        requireApproval()
        given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/sca/approvals/$approvalId").then().statusCode(403)
    }

    @Test
    @Order(3)
    @TestSecurity(user = "sca-test-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-checker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-checker"),
        ],
    )
    fun `a distinct checker approves the exact revocation target`() {
        requireApproval()
        given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/sca/approvals/$approvalId").then().statusCode(200)
            .body("status", equalTo("APPROVED"))
            // The OPA resource is the party; the approval is pinned to the exact device by the
            // request fingerprint the interceptor records (#11675), proven by the next stage.
            .body("resourceId", equalTo("$party"))
    }

    @Test
    @Order(4)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `approval for one device cannot revoke another device of the same party`() {
        requireApproval()
        given().header("X-Approval-Id", approvalId).delete(path(secondDevice)).then().statusCode(202)
        assertThat(revoked(secondDevice)).isFalse()
    }

    @Test
    @Order(5)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `the original approved target can be revoked exactly once`() {
        requireApproval()
        given().header("X-Approval-Id", approvalId).delete(path(firstDevice)).then().statusCode(204)
        assertThat(revoked(firstDevice)).isTrue()
        given().header("X-Approval-Id", approvalId).delete(path(secondDevice)).then().statusCode(202)
        assertThat(revoked(secondDevice)).isFalse()
    }

    @Test
    @Order(6)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `enrollment is parked before writing its credential`() {
        enrollmentApprovalId = given().contentType("application/json").body(enrollment)
            .post(enrollmentPath()).then().statusCode(202).extract().path("approvalId")
        assertThat(enrolled()).isFalse()
    }

    @Test
    @Order(7)
    @TestSecurity(user = "sca-test-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-checker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-checker"),
        ],
    )
    fun `checker can list and approve the pending enrollment`() {
        assertThat(enrollmentApprovalId).isNotBlank()
        val pending: List<String> = given().get("/api/v1/sca/approvals?limit=200").then()
            .statusCode(200).extract().path("id")
        assertThat(pending).contains(enrollmentApprovalId)
        given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/sca/approvals/$enrollmentApprovalId").then().statusCode(200)
            .body("status", equalTo("APPROVED"))
    }

    @Test
    @Order(8)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `changed credential key algorithm or party cannot borrow enrollment approval`() {
        assertThat(enrollmentApprovalId).isNotBlank()
        val variants = listOf(
            enrollment + ("credentialId" to "changed-credential"),
            enrollment + ("publicKey" to newPublicKey()),
            enrollment + ("algorithm" to "ED25519"),
        )
        for (request in variants) {
            given().header("X-Approval-Id", enrollmentApprovalId).contentType("application/json").body(request)
                .post(enrollmentPath()).then().statusCode(202)
        }
        given().header("X-Approval-Id", enrollmentApprovalId).contentType("application/json").body(enrollment)
            .post("/api/v1/sca/parties/${UUID.randomUUID()}/devices").then().statusCode(202)
        assertThat(enrolled()).isFalse()
        given().header("X-Approval-Id", enrollmentApprovalId).contentType("application/json").body(enrollment)
            .post(enrollmentPath()).then().statusCode(201)
            .body("credentialId", equalTo(enrollment.getValue("credentialId")))
        assertThat(enrolled()).isTrue()
        given().header("X-Approval-Id", enrollmentApprovalId).contentType("application/json").body(enrollment)
            .post(enrollmentPath()).then().statusCode(202)
    }

    @Test
    @Order(9)
    @TestSecurity(user = "sca-test-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-checker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-checker"),
        ],
    )
    fun `approval endpoint rejects missing bodies unknown ids and repeated decisions`() {
        given().contentType("application/json").body("null")
            .patch("/api/v1/sca/approvals/$enrollmentApprovalId").then().statusCode(400)
        given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/sca/approvals/${UUID.randomUUID()}").then().statusCode(404)
        given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/sca/approvals/$enrollmentApprovalId").then().statusCode(409)
    }

    @Test
    @Order(10)
    @TestSecurity(user = "sca-test-customer", roles = ["ROLE_CUSTOMER"])
    fun `customer cannot read or decide the operator queue`() {
        given().get("/api/v1/sca/approvals").then().statusCode(403)
        given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/sca/approvals/$enrollmentApprovalId").then().statusCode(403)
    }

    @Test
    @Order(11)
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `edge self service enrollment retains its existing policy exemption`() {
        given().contentType("application/json")
            .body(enrollment + ("credentialId" to "edge-${UUID.randomUUID()}"))
            .post(enrollmentPath()).then().statusCode(201)
    }

    @Test
    @Order(12)
    @TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
        ],
    )
    fun `shared service consume reaches domain validation under its existing exemption`() {
        given().contentType("application/json").body(mapOf("partyId" to party))
            .post("/api/v1/sca/challenges/${UUID.randomUUID()}/consume").then().statusCode(404)
    }

    @Test
    @Order(13)
    @TestSecurity(user = "536a4369-2604-439e-bab1-3c681e5a513d", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "536a4369-2604-439e-bab1-3c681e5a513d"),
            Claim(key = "azp", value = "openbank-app"),
            Claim(key = "preferred_username", value = "536a4369-2604-439e-bab1-3c681e5a513d"),
        ],
    )
    fun `customer step-up replaces the checker for their own credential but a foreign party is refused`() {
        val owner = UUID.fromString("536a4369-2604-439e-bab1-3c681e5a513d")
        val ownDevice = UUID.randomUUID()
        seedDevices(owner, listOf(ownDevice))
        val ownPath = "/api/v1/sca/parties/$owner/devices/$ownDevice"
        given().delete(ownPath).then().statusCode(400)
        given().header("X-SCA-Challenge-Id", approvedRevocation(owner, ownDevice)).delete(ownPath)
            .then().statusCode(204)
        assertThat(revoked(ownDevice)).isTrue()
        given().delete(path(secondDevice)).then().statusCode(403)
    }

    @Test
    @Order(14)
    @TestSecurity(user = "sca-test-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-checker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-checker"),
        ],
    )
    fun `checker can inspect the authorization after it leaves the pending queue`() {
        assertThat(enrollmentApprovalId).isNotBlank()
        given().get("/api/v1/sca/approvals/$enrollmentApprovalId").then().statusCode(200)
            .body("status", equalTo("EXECUTED"))
            .body("makerId", equalTo("sca-test-maker"))
            .body("decidedBy", equalTo("sca-test-checker"))
        given().get("/api/v1/sca/approvals/${UUID.randomUUID()}").then().statusCode(404)
    }

    @Test
    @Order(15)
    @TestSecurity(user = "sca-test-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-checker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-checker"),
        ],
    )
    fun `the summary a checker reads is the one bound at creation, not re-derived after execution`() {
        requireApproval()
        // Rendered while the device was active; it has since been revoked by this approval, and the
        // stored summary must still describe the target as the checker saw it.
        val revoke: String = given().get("/api/v1/sca/approvals/$approvalId").then().statusCode(200)
            .body("status", equalTo("EXECUTED")).extract().path("summary")
        assertThat(revoke).startsWith(
            "action=device.revoke party=$party device=${firstDevice.toString().take(8)}… " +
                "credential=flow-${firstDevice.toString().take(3)}… algorithm=ES256 enrolledAt=",
        ).matches(".*enrolledAt=\\d{4}-\\d{2}-\\d{2}$")
        val enroll: String = given().get("/api/v1/sca/approvals/$enrollmentApprovalId").then().statusCode(200)
            .extract().path("summary")
        assertThat(enroll)
            .startsWith("action=device.enroll party=$party credential=flow-enr… algorithm=ES256 keySha256=")
            .doesNotContain(enrollment.getValue("publicKey"))
            .doesNotContain(enrollment.getValue("publicKey").take(24))
            .matches(".*keySha256=[0-9a-f]{8}$")
    }

    @Test
    @Order(16)
    @TestSecurity(user = "sca-test-maker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "sca-test-maker"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "sca-test-maker"),
        ],
    )
    fun `a parked consume shows the creditor masked to its last four characters`() {
        val iban = "CZ6508000000192000145399"
        val parked: String = given().contentType("application/json")
            .body(mapOf("partyId" to party, "amount" to "1250.50", "currency" to "CZK", "creditor" to iban))
            .post("/api/v1/sca/challenges/${UUID.randomUUID()}/consume").then().statusCode(202)
            .extract().path("approvalId")
        val listed: List<String?> = given().get("/api/v1/sca/approvals?limit=200").then().statusCode(200)
            .extract().path("summary")
        val summary: String = given().get("/api/v1/sca/approvals/$parked").then().statusCode(200)
            .header("Cache-Control", equalTo("no-store")).extract().path("summary")
        assertThat(listed).contains(summary)
        assertThat(summary).contains("amount=1250.50 CZK").contains("creditor=…5399")
            .doesNotContain(iban).doesNotContain(iban.dropLast(4))
    }

    private fun enrolled(): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM sca_enrolled_devices WHERE credential_id = ?)")
            .use { query ->
                query.setString(1, enrollment.getValue("credentialId"))
                query.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getBoolean(1)
                }
            }
    }

    private fun enrollmentPath() = "/api/v1/sca/parties/$party/devices"

    private fun seedDevices(partyId: UUID = party, devices: List<UUID> = listOf(firstDevice, secondDevice)) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO sca_enrolled_devices " +
                    "(id, party_id, credential_id, public_key_spki, algorithm, created_at) " +
                    "VALUES (?, ?, ?, 'test-public-key', 'ES256', now())",
            ).use { query ->
                for (device in devices) {
                    query.setObject(1, device)
                    query.setObject(2, partyId)
                    query.setString(3, "flow-$device")
                    assertThat(query.executeUpdate()).isEqualTo(1)
                }
            }
        }
    }

    private fun approvedRevocation(owner: UUID, device: UUID): UUID = UUID.randomUUID().also { id ->
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO sca_challenges (id, party_id, purpose, method, status, expires_at, created_at, " +
                    "attempt_count, max_attempts, dynamic_device_id, decided_by_party_id, decided_by_credential_id) " +
                    "VALUES (?, ?, 'DEVICE_REVOCATION', 'PUSH_NOTIFICATION', 'COMPLETED', " +
                    "now() + interval '5 minutes', now(), 0, 3, ?, ?, ?)",
            ).use { query ->
                query.setObject(1, id)
                query.setObject(2, owner)
                query.setObject(3, device)
                query.setObject(4, owner)
                query.setString(5, "flow-$device")
                assertThat(query.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private fun revoked(id: UUID): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT revoked_at IS NOT NULL FROM sca_enrolled_devices WHERE id = ?",
        ).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getBoolean(1)
            }
        }
    }

    private fun requireApproval() {
        assertThat(approvalId).describedAs("the maker stage must have created an approval").isNotBlank()
    }

    private fun path(device: UUID) = "/api/v1/sca/parties/$party/devices/$device"

    private companion object {
        val party: UUID = UUID.randomUUID()
        val firstDevice: UUID = UUID.randomUUID()
        val secondDevice: UUID = UUID.randomUUID()
        var approvalId: String = ""
        var enrollmentApprovalId: String = ""
        val enrollment = mapOf(
            "credentialId" to "flow-enroll-${UUID.randomUUID()}",
            "publicKey" to newPublicKey(),
            "algorithm" to "ES256",
        )

        fun newPublicKey(): String {
            val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
            return Base64.getEncoder().encodeToString(keys.public.encoded)
        }
    }
}

class ScaFourEyesProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "authz.enforce" to "true",
        "authz.four-eyes.enforce" to "true",
        "quarkus.scheduler.enabled" to "false",
        "openbank.outbox.dispatch-enabled" to "false",
    )
}
