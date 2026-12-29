// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.integration

import com.openbank.sca.it.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.response.ValidatableResponse
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

private const val OLD_ENOUGH = "73 hours"

/**
 * #19204: the customer edge revokes a customer's device only with that customer's approved
 * DEVICE_REVOCATION challenge for exactly that device, spent in the revocation's transaction. Real HTTP
 * and PostgreSQL; the device decisions are real signatures. Only the challenge row is inserted, to set
 * states the API does not offer ([ScaOidcApprovalIT] raises it over HTTP with a real edge token).
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedisTestResource::class)
@TestProfile(OutboxDispatchDisabledProfile::class)
@TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "service-account-openbank-edge"),
        Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = "service-account-openbank-edge"),
    ],
)
class ScaDeviceRevocationStepUpIT {
    @Inject lateinit var dataSource: DataSource

    private val customer: UUID = UUID.fromString("2f6f6c0e-6c53-4d0a-9a5e-0d1f6a1c7b42")

    @Test
    fun `an approved challenge revokes exactly its device and is spent in the same transaction`() {
        val signer = device()
        val target = device()
        val challenge = approved(target, signer)

        revoke(target, challenge).statusCode(204)

        assertThat(
            count(
                "sca_enrolled_devices d JOIN sca_outbox o ON o.aggregate_id = d.id " +
                    "JOIN sca_challenges c ON c.id = '$challenge'",
                "d.id = '${target.id}' AND d.revoked_at IS NOT NULL AND o.event_type = 'DEVICE_REVOKED' " +
                    "AND c.consumed_at IS NOT NULL AND c.status = 'COMPLETED' " +
                    "AND c.decided_by_credential_id = '${signer.credential}' " +
                    "AND d.xmin = o.xmin AND c.xmin = d.xmin " +
                    "AND o.payload::jsonb ->> 'actorId' = 'service-account-openbank-edge' " +
                    "AND o.payload::jsonb ->> 'challengeId' = c.id::text " +
                    "AND o.payload::jsonb ->> 'approvingCredentialId' = '${signer.credential}'",
            ),
        ).isEqualTo(1)
        assertActive(signer)
    }

    @Test
    fun `the device being revoked may sign its own revocation`() {
        val target = device()
        val challenge = approved(target, target)

        revoke(target, challenge).statusCode(204)

        assertRevokedOnce(target)
        // Consumed, not swept up by the cancellation of the device's other unspent approvals.
        assertThat(count("sca_challenges", "id = '$challenge' AND status = 'COMPLETED' AND consumed_at IS NOT NULL"))
            .isEqualTo(1)
    }

    @Test
    fun `a missing or malformed challenge header is a clear 400 and revokes nothing`() {
        val target = device()
        given().delete(path(target)).then().statusCode(400).body("message", containsString("X-SCA-Challenge-Id"))
        for (malformed in listOf("not-a-uuid", "")) {
            given().header("X-SCA-Challenge-Id", malformed).delete(path(target)).then().statusCode(400)
                .body("message", containsString("X-SCA-Challenge-Id"))
        }
        assertActive(target)
    }

    @Test
    @TestSecurity(user = "2f6f6c0e-6c53-4d0a-9a5e-0d1f6a1c7b42", roles = ["ROLE_CUSTOMER", "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "2f6f6c0e-6c53-4d0a-9a5e-0d1f6a1c7b42"),
            Claim(key = "azp", value = "openbank-app"),
            Claim(key = "preferred_username", value = "2f6f6c0e-6c53-4d0a-9a5e-0d1f6a1c7b42"),
        ],
    )
    fun `a customer token is refused even for its own device`() = assertRefused()

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "service-account-openbank-services"),
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
        ],
    )
    fun `another machine is refused whatever roles it holds`() = assertRefused()

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "service-account-openbank-edge"),
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `the edge name issued to another client is refused`() = assertRefused()

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
    fun `the edge name without verified claims is refused`() = assertRefused()

    /** Policy enforcement is off in this profile, so these answers are the service's own. */
    private fun assertRefused() {
        val target = device()
        val challenge = challenge("DEVICE_REVOCATION", target.id).also { complete(it, target) }
        given().delete(path(target)).then().statusCode(403)
        revoke(target, challenge).statusCode(403)
        assertActive(target)
        assertUnspent(challenge)
    }

    @Test
    fun `a challenge for device A cannot revoke device B`() {
        val a = device()
        val b = device()
        val challenge = approved(a, a)

        revoke(b, challenge).statusCode(409)

        assertActive(a)
        assertActive(b)
        assertUnspent(challenge)
    }

    @Test
    fun `an approval of another purpose is not a revocation approval`() {
        val target = device()
        val login = challenge("LOGIN", null)
        sign(login, target, "$login|APPROVED||||").statusCode(200)
        // Even if a row of another purpose somehow named the device, the purpose still decides.
        val mislabelled = challenge("CARD_MANAGEMENT", target.id)
        complete(mislabelled, target)

        for (challenge in listOf(login, mislabelled)) {
            revoke(target, challenge).statusCode(409)
            assertUnspent(challenge)
        }
        assertActive(target)
    }

    @Test
    fun `another party's challenge answers like one that does not exist`() {
        val target = device()
        val stranger = UUID.randomUUID()
        val foreign = challenge("DEVICE_REVOCATION", target.id, stranger)
        execute(
            "UPDATE sca_challenges SET status = 'COMPLETED', decided_by_party_id = '$stranger', " +
                "decided_by_credential_id = 'stranger' WHERE id = '$foreign'",
        )
        val unknown = UUID.randomUUID()

        val answers = listOf(foreign, unknown).map {
            revoke(target, it).statusCode(404).extract().path<String>("message").replace(it.toString(), "<id>")
        }

        assertThat(answers.toSet()).hasSize(1)
        assertActive(target)
        assertUnspent(foreign)
    }

    @Test
    fun `an undecided or denied challenge revokes nothing`() {
        val target = device()
        val undecided = challenge("DEVICE_REVOCATION", target.id)
        revoke(target, undecided).statusCode(400).body("code", equalTo("SCA_CHALLENGE_PENDING"))

        val denied = challenge("DEVICE_REVOCATION", target.id)
        sign(denied, target, "$denied|DENIED|DEVICE_REVOCATION|${target.id}", "DENIED").statusCode(200)
        repeat(4) { revoke(target, denied).statusCode(400).body("code", equalTo("VALIDATION_ERROR")) }
        assertThat(count("sca_challenges", "id = '$denied' AND status = 'FAILED'")).isEqualTo(1)

        // The same over the consume endpoint every other approval goes through.
        val login = challenge("LOGIN", null)
        sign(login, target, "$login|DENIED||||", "DENIED").statusCode(200)
        repeat(4) {
            given().contentType("application/json").body("""{"partyId":"$customer"}""")
                .post("/api/v1/sca/challenges/$login/consume").then()
                .statusCode(400).body("code", equalTo("VALIDATION_ERROR"))
        }
        assertUnspent(login)

        assertActive(target)
        assertUnspent(undecided)
        assertUnspent(denied)
    }

    @Test
    fun `a completed challenge no device decided is not an approval`() {
        val target = device()
        val challenge = challenge("DEVICE_REVOCATION", target.id)
        execute("UPDATE sca_challenges SET status = 'COMPLETED', completed_at = now() WHERE id = '$challenge'")
        revoke(target, challenge).statusCode(400)
        assertActive(target)
    }

    @Test
    fun `an expired approval revokes nothing`() {
        val target = device()
        val challenge = approved(target, target)
        execute("UPDATE sca_challenges SET expires_at = now() - interval '1 second' WHERE id = '$challenge'")

        revoke(target, challenge).statusCode(422)

        assertActive(target)
        assertUnspent(challenge)
    }

    @Test
    fun `a spent challenge cannot be replayed`() {
        val target = device()
        val challenge = approved(target, target)
        revoke(target, challenge).statusCode(204)
        revoke(target, challenge).statusCode(409)
        assertRevokedOnce(target)
    }

    @Test
    fun `an already revoked device is a no-op that leaves a valid challenge unspent`() {
        val signer = device()
        val target = device()
        revoke(target, approved(target, signer)).statusCode(204)

        val second = approved(target, signer)
        revoke(target, second).statusCode(204)

        assertUnspent(second)
        assertRevokedOnce(target)
    }

    @Test
    fun `concurrent use of one challenge succeeds exactly once`() {
        val signer = device()
        val target = device()
        // Promoted beforehand, so every racer passes the unlocked check and meets at the row lock.
        val challenge = challenge("DEVICE_REVOCATION", target.id).also { complete(it, signer) }

        val statuses = race(List(8) { target to challenge })

        assertThat(statuses.count { it == 204 }).`as`(statuses.toString()).isEqualTo(1)
        assertThat(statuses.filter { it != 204 }).containsOnly(409)
        assertRevokedOnce(target)
    }

    @Test
    fun `two devices approving each other's revocation cannot both succeed or deadlock`() {
        repeat(10) {
            val a = device()
            val b = device()
            val revokeA = challenge("DEVICE_REVOCATION", a.id).also { complete(it, b) }
            val revokeB = challenge("DEVICE_REVOCATION", b.id).also { complete(it, a) }

            val statuses = race(listOf(a to revokeA, b to revokeB))

            // The loser's signer has just been revoked, which cancelled its approval.
            assertThat(statuses).containsExactlyInAnyOrder(204, 400)
            assertThat(count("sca_enrolled_devices", "id IN ('${a.id}','${b.id}') AND revoked_at IS NULL"))
                .isEqualTo(1)
        }
    }

    @Test
    fun `a device enrolled less than 72 hours ago cannot approve a revocation`() {
        val owned = device()
        val young = device(enrolledAgo = "71 hours 59 minutes")
        val challenge = challenge("DEVICE_REVOCATION", owned.id)

        signRevocation(challenge, owned, young).statusCode(403)
        assertThat(count("sca_device_decisions", "challenge_id = '$challenge'")).isZero()
        revoke(owned, challenge).statusCode(400)
        assertActive(owned)

        // The same challenge is still open to a device that is old enough.
        signRevocation(challenge, owned, owned).statusCode(200)
        revoke(owned, challenge).statusCode(204)
    }

    @Test
    fun `a foreign device answers like an unknown one and does not spend the challenge`() {
        val signer = device()
        val foreign = device(party = UUID.randomUUID())
        val answers = listOf(foreign.id, UUID.randomUUID()).map { id ->
            val challenge = challenge("DEVICE_REVOCATION", id).also { complete(it, signer) }
            val message = given().header("X-SCA-Challenge-Id", challenge)
                .delete("/api/v1/sca/parties/$customer/devices/$id").then().statusCode(404)
                .extract().path<String>("message").replace(id.toString(), "<id>")
            assertUnspent(challenge)
            message
        }
        assertThat(answers.toSet()).hasSize(1)
        assertActive(foreign)
    }

    @Test
    fun `a revocation that fails leaves the challenge unspent and usable`() {
        val target = device()
        val challenge = approved(target, target)
        val constraint = "reject_stepup_${target.id.toString().replace("-", "")}"
        execute(
            "ALTER TABLE sca_outbox ADD CONSTRAINT $constraint " +
                "CHECK (event_type <> 'DEVICE_REVOKED' OR aggregate_id <> '${target.id}'::uuid)",
        )
        try {
            revoke(target, challenge).statusCode(409)
            assertActive(target)
            assertUnspent(challenge)
        } finally {
            execute("ALTER TABLE sca_outbox DROP CONSTRAINT $constraint")
        }
        revoke(target, challenge).statusCode(204)
        assertRevokedOnce(target)
    }

    @Test
    @TestSecurity(user = "stepup-operator", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "stepup-operator"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "stepup-operator"),
        ],
    )
    fun `an operator still revokes without a challenge, and nobody spends one through consume`() {
        val target = device()
        val challenge = challenge("DEVICE_REVOCATION", target.id).also { complete(it, target) }
        given().contentType("application/json").body(mapOf("partyId" to customer))
            .post("/api/v1/sca/challenges/$challenge/consume").then().statusCode(403)
        assertUnspent(challenge)

        given().delete(path(target)).then().statusCode(204)
        assertRevokedOnce(target)
        assertThat(
            count(
                "sca_outbox",
                "aggregate_id = '${target.id}' AND payload::jsonb @> " +
                    "'{\"challengeId\": null, \"approvingCredentialId\": null}'",
            ),
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "stepup-operator", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "stepup-operator"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "stepup-operator"),
        ],
    )
    fun `the challenge header is ignored for an operator`() {
        val signer = device()
        val target = device()
        val valid = challenge("DEVICE_REVOCATION", target.id).also { complete(it, signer) }
        revoke(target, valid).statusCode(204)
        assertRevokedOnce(target)
        assertUnspent(valid)

        val another = device()
        given().header("X-SCA-Challenge-Id", "not-a-uuid").delete(path(another)).then().statusCode(204)
        assertRevokedOnce(another)
    }

    private fun path(device: StepUpDevice) = "/api/v1/sca/parties/$customer/devices/${device.id}"

    private fun revoke(device: StepUpDevice, challenge: UUID): ValidatableResponse =
        given().header("X-SCA-Challenge-Id", challenge).delete(path(device)).then()

    private fun race(requests: List<Pair<StepUpDevice, UUID>>): List<Int> =
        // Dedicated threads inherit Quarkus' test classloader; the common pool does not.
        Executors.newFixedThreadPool(requests.size).use { executor ->
            val start = CountDownLatch(1)
            val running = requests.map { (device, challenge) ->
                executor.submit(
                    Callable {
                        start.await()
                        revoke(device, challenge).extract().statusCode()
                    },
                )
            }
            start.countDown()
            running.map { it.get(30, TimeUnit.SECONDS) }
        }

    private fun approved(target: StepUpDevice, signer: StepUpDevice): UUID =
        challenge("DEVICE_REVOCATION", target.id).also { signRevocation(it, target, signer).statusCode(200) }

    private fun signRevocation(challenge: UUID, target: StepUpDevice, signer: StepUpDevice): ValidatableResponse =
        sign(challenge, signer, "$challenge|APPROVED|DEVICE_REVOCATION|${target.id}")

    private fun sign(
        challenge: UUID,
        signer: StepUpDevice,
        payload: String,
        decision: String = "APPROVED",
    ): ValidatableResponse {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(signer.keys.private)
            update(payload.toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(sign())
        }
        return given().contentType("application/json")
            .body(mapOf("credentialId" to signer.credential, "decision" to decision, "signature" to signature))
            .post("/api/v1/sca/challenges/$challenge/decision").then()
    }

    /** What promoting [signer]'s approval writes, for tests about what happens afterwards. */
    private fun complete(challenge: UUID, signer: StepUpDevice) = execute(
        "INSERT INTO sca_device_decisions (challenge_id, credential_id, decision, signature_b64, " +
            "signed_payload_b64, decided_at, expires_at, challenge_version, deciding_party_id) " +
            "SELECT id, '${signer.credential}', 'APPROVED', 'c2ln', 'cGF5', now(), expires_at, 0, party_id " +
            "FROM sca_challenges WHERE id = '$challenge'; " +
            "UPDATE sca_challenges SET status = 'COMPLETED', completed_at = now(), " +
            "decided_by_party_id = party_id, decided_by_credential_id = '${signer.credential}' " +
            "WHERE id = '$challenge'",
    )

    private fun challenge(purpose: String, deviceId: UUID?, party: UUID = customer): UUID = UUID.randomUUID().also {
        val linked = deviceId?.let { id -> "'$id'" } ?: "NULL"
        execute(
            "INSERT INTO sca_challenges (id, party_id, purpose, method, status, expires_at, created_at, " +
                "attempt_count, max_attempts, dynamic_device_id) VALUES ('$it', '$party', '$purpose', " +
                "'PUSH_NOTIFICATION', 'PENDING', now() + interval '5 minutes', now(), 0, 3, $linked)",
        )
    }

    private fun device(party: UUID = customer, enrolledAgo: String = OLD_ENOUGH): StepUpDevice {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        val device = StepUpDevice(UUID.randomUUID(), keys)
        execute(
            "INSERT INTO sca_enrolled_devices (id, party_id, credential_id, public_key_spki, algorithm, created_at) " +
                "VALUES ('${device.id}', '$party', '${device.credential}', " +
                "'${Base64.getEncoder().encodeToString(keys.public.encoded)}', 'ES256', " +
                "now() - interval '$enrolledAgo')",
        )
        return device
    }

    private fun assertActive(device: StepUpDevice) {
        assertThat(count("sca_enrolled_devices", "id = '${device.id}' AND revoked_at IS NULL")).isEqualTo(1)
        assertThat(count("sca_outbox", "aggregate_id = '${device.id}'")).isZero()
    }

    private fun assertRevokedOnce(device: StepUpDevice) {
        assertThat(count("sca_enrolled_devices", "id = '${device.id}' AND revoked_at IS NOT NULL")).isEqualTo(1)
        assertThat(count("sca_outbox", "aggregate_id = '${device.id}' AND event_type = 'DEVICE_REVOKED'"))
            .isEqualTo(1)
    }

    private fun assertUnspent(challenge: UUID) {
        assertThat(count("sca_challenges", "id = '$challenge' AND consumed_at IS NULL")).isEqualTo(1)
    }

    private fun count(table: String, predicate: String): Long = dataSource.connection.use { connection ->
        connection.createStatement().use { query ->
            query.executeQuery("SELECT count(*) FROM $table WHERE $predicate").use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun execute(sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }
}

private data class StepUpDevice(val id: UUID, val keys: KeyPair) {
    val credential: String = "stepup-$id"
}
