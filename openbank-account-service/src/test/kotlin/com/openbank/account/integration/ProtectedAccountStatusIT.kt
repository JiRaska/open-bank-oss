// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.usecase.ProtectedAccountStatusService
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.impl.RedisIdempotencyStore
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.arc.ClientProxy
import io.quarkus.redis.datasource.ReactiveRedisDataSource
import io.quarkus.test.junit.QuarkusMock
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
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

/**
 * Real HTTP for the protection-status reads and the front-line client-document hand-over;
 * rows seeded and probed with plain JDBC.
 */
@QuarkusTest
@TestProfile(ProtectedAccountStatusIT.Profile::class)
class ProtectedAccountStatusIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getEnabledAlternatives(): MutableSet<Class<*>> =
            mutableSetOf(StubPartyDirectory::class.java, VerifiedCourtNotice::class.java)

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_status_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var service: ProtectedAccountStatusService

    @Inject
    lateinit var idempotencyStore: IdempotencyStore

    @Inject
    lateinit var redis: ReactiveRedisDataSource

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    private fun established(): Triple<UUID, UUID, UUID> {
        val party = UUID.randomUUID()
        val account = db.seedAccount(party)
        val request = db.seedPending(party, today)
        db.sql(
            "UPDATE protected_account_requests SET status = 'ESTABLISHED', approved_by = 'legal-checker', " +
                "approved_by_sub = 'legal-checker', " +
                "opened_account_id = ?, account_id = ?, established_on = ? WHERE id = ?",
            account,
            account,
            today,
            request,
        )
        return Triple(party, account, request)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
            Claim(key = "sub", value = "sa-edge"),
        ],
    )
    fun `customer-edge client reads party status only`() {
        val (party, account, request) = established()
        given().get("/api/v1/parties/$party/protection").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getBoolean("protected")).isTrue()
                assertThat(it.getString("designatedAccountId")).isEqualTo(account.toString())
                assertThat(it.getMap<String, Any>("")).containsKeys("protectedAmount", "remaining")
            }
        given().get("/api/v1/accounts/$account/protection").then().statusCode(403)
        handOver(request).then().statusCode(403)
        given().get(docPath(request)).then().statusCode(403)
        given().get("${ProtectedAccountApiIT.PATH}/$request").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-party", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-party"),
            Claim(key = "preferred_username", value = "service-account-openbank-party"),
            Claim(key = "sub", value = "sa-party"),
        ],
    )
    fun `party-service client reads party status only, and sees a request behind an established one`() {
        val (party, account, request) = established()
        fun inProgress() = given().get("/api/v1/parties/$party/protection").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getString("status")).isEqualTo("ESTABLISHED") }
            .getBoolean("requestInProgress")
        assertThat(inProgress()).isFalse()
        db.seedPending(party, today)
        assertThat(inProgress()).isTrue()

        given().get("/api/v1/accounts/$account/protection").then().statusCode(403)
        handOver(request).then().statusCode(403)
        given().get(docPath(request)).then().statusCode(403)
        given().get("${ProtectedAccountApiIT.PATH}/$request").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-billing", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = "service-account-openbank-billing"),
            Claim(key = "sub", value = "sa-billing"),
        ],
    )
    fun `any other ROLE_API machine is refused the party status`() {
        val (party, _, _) = established()
        given().get("/api/v1/parties/$party/protection").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "api-person", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "api-person"),
            Claim(key = "sub", value = "api-person"),
        ],
    )
    fun `a staff token holding only ROLE_API is refused the party status`() {
        val (party, _, _) = established()
        given().get("/api/v1/parties/$party/protection").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `operator reads account and party protection status`() {
        val (party, account, request) = established()
        given().get("/api/v1/accounts/$account/protection").then().statusCode(200).extract().jsonPath().also {
            assertThat(it.getBoolean("protected")).isTrue()
            assertThat(it.getString("requestId")).isEqualTo(request.toString())
            assertThat(it.getString("status")).isEqualTo("ESTABLISHED")
            assertThat(it.getString("designatedAccountId")).isEqualTo(account.toString())
            assertThat(it.getString("designatedAt")).isEqualTo(today.toString())
            assertThat(it.getMap<String, Any>("")).doesNotContainKeys("debtorLegalName", "courtNoticeReference")
        }
        given().get("/api/v1/parties/$party/protection").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getBoolean("protected")).isTrue()
                assertThat(it.getString("designatedAccountId")).isEqualTo(account.toString())
            }

        // another account of the same party is NOT the protected one
        val other = db.seedAccount(party)
        given().get("/api/v1/accounts/$other/protection").then().statusCode(200)
            .extract().jsonPath().also { assertThat(it.getBoolean("protected")).isFalse() }

        // no request at all: the status is an explicit null, which is what customer-edge reads as "none"
        val unprotected = UUID.randomUUID().also { db.seedAccount(it) }
        given().get("/api/v1/parties/$unprotected/protection").then().statusCode(200)
            .extract().jsonPath().getMap<String, Any?>("").also {
                assertThat(it).containsEntry("protected", false).containsEntry("status", null)
            }

        // a pending request is reported, never as protection
        val pendingParty = UUID.randomUUID()
        val pending = db.seedPending(pendingParty, today)
        given().get("/api/v1/parties/$pendingParty/protection").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getBoolean("protected")).isFalse()
                assertThat(it.getString("status")).isEqualTo("PENDING_APPROVAL")
                assertThat(it.getString("requestId")).isEqualTo(pending.toString())
                assertThat(it.getString("designatedAccountId")).isNull()
                assertThat(it.getBoolean("withdrawalPending")).isFalse()
            }

        // the party read says that a withdrawal awaits its second identity, and nothing about it
        db.sql(
            "UPDATE protected_account_requests SET withdrawal_requested_by = 'front-op', " +
                "withdrawal_requested_by_sub = 'front-op', " +
                "withdrawal_reason = 'r-secret', withdrawal_document_ref = 'd-secret', " +
                "withdrawal_requested_at = now() WHERE id = ?",
            pending,
        )
        given().get("/api/v1/parties/$pendingParty/protection").then().statusCode(200).extract().also {
            assertThat(it.jsonPath().getBoolean("withdrawalPending")).isTrue()
            assertThat(it.asString()).doesNotContain("front-op", "r-secret", "d-secret")
        }
        assertThat(given().get("/api/v1/accounts/$account/protection").then().extract().asString())
            .doesNotContain("withdrawalPending", "requestInProgress")
    }

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `established protection survives fifty newer requests`() {
        val (party, account, established) = established()
        db.sql(
            "UPDATE protected_account_requests SET created_at = now() - interval '2 hours' WHERE id = ?",
            established,
        )
        repeat(50) { index ->
            val pending = db.seedPending(party, today)
            db.sql(
                "UPDATE protected_account_requests SET created_at = " +
                    "now() - interval '1 hour' + (? * interval '1 second') WHERE id = ?",
                index,
                pending,
            )
        }

        given().get("/api/v1/parties/$party/protection").then().statusCode(200).extract().jsonPath().also {
            assertThat(it.getBoolean("protected")).isTrue()
            assertThat(it.getString("requestId")).isEqualTo(established.toString())
            assertThat(it.getString("designatedAccountId")).isEqualTo(account.toString())
        }
        given().get("/api/v1/accounts/$account/protection").then().statusCode(200).extract().jsonPath().also {
            assertThat(it.getBoolean("protected")).isTrue()
            assertThat(it.getString("requestId")).isEqualTo(established.toString())
        }
    }

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `unknown account or party is 404`() {
        // a code of their own: customer-edge reads the party one as "none" and any other 404 as a failure
        mapOf("accounts" to "PROTECTION_ACCOUNT_NOT_FOUND", "parties" to "PROTECTION_PARTY_NOT_FOUND")
            .forEach { (kind, code) ->
                val body = given().get("/api/v1/$kind/${UUID.randomUUID()}/protection").then().statusCode(404)
                    .extract().jsonPath()
                assertThat(body.getString("code")).isEqualTo(code)
            }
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
    fun `viewer is refused both reads and the hand-over`() {
        val (party, account, request) = established()
        given().get("/api/v1/accounts/$account/protection").then().statusCode(403)
        given().get("/api/v1/parties/$party/protection").then().statusCode(403)
        handOver(request).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "admin", roles = ["ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "admin"),
            Claim(key = "sub", value = "admin"),
        ],
    )
    fun `admin is refused both reads and the hand-over`() {
        val (party, account, request) = established()
        given().get("/api/v1/accounts/$account/protection").then().statusCode(403)
        given().get("/api/v1/parties/$party/protection").then().statusCode(403)
        handOver(request).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [OPERATOR, "ROLE_LEGAL_INTAKE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "sub", value = "sa-services"),
        ],
    )
    fun `a machine principal holding operator and legal roles is refused`() {
        val (party, account, request) = established()
        given().get("/api/v1/accounts/$account/protection").then().statusCode(403)
        given().get("/api/v1/parties/$party/protection").then().statusCode(403)
        handOver(request).then().statusCode(403)
        assertThat(db.query("SELECT count(*) FROM protected_account_client_documents WHERE request_id = ?", request))
            .isEqualTo("0")
    }

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `operator hand-over is stored unverified and changes nothing on the request`() {
        val party = UUID.randomUUID()
        val request = db.seedPending(party, today)
        db.sql(
            "UPDATE protected_account_requests SET escalation_reason = 'ESTABLISHMENT_OVERDUE', " +
                "escalated_at = now() WHERE id = ?",
            request,
        )
        val before = snapshot(request)

        val body = handOver(request).then().statusCode(201).extract().jsonPath()
        assertThat(body.getString("verification")).isEqualTo("UNVERIFIED")
        assertThat(body.getString("suppliedBy")).isEqualTo("front-op")
        assertThat(body.getInt("sizeBytes")).isEqualTo(PDF.size)
        assertThat(body.getMap<String, Any>("")).doesNotContainKeys("contentBase64", "reference", "fileName")

        assertThat(snapshot(request)).isEqualTo(before)
        assertThat(
            db.query("SELECT verification FROM protected_account_client_documents WHERE request_id = ?", request),
        )
            .isEqualTo("UNVERIFIED")
        assertThat(db.outboxTypes(request)).isEmpty()

        // the front-line still cannot record the court's notice itself
        given().header("Idempotency-Key", UUID.randomUUID().toString()).contentType(ContentType.JSON)
            .body(
                mapOf(
                    "reference" to "12 EXE 1/2026",
                    "receivedOn" to today.toString(),
                    "payerAccount" to "1/0100",
                    "enforcedAccount" to "2/0300",
                    "sourceMessageId" to "dm-${UUID.randomUUID()}",
                ),
            )
            .post("${ProtectedAccountApiIT.PATH}/$request/court-notice").then().statusCode(403)
        assertThat(snapshot(request)).isEqualTo(before)
    }

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `hand-over timestamps have database precision and replay unchanged`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val key = UUID.randomUUID().toString()
        val suppliedAt = Instant.parse("2026-12-16T12:00:00.123456789Z")
        val expected = Instant.parse("2026-12-16T12:00:00.123456Z")
        val real = ClientProxy.unwrap(service) as ProtectedAccountStatusService
        real.clock = Clock.fixed(suppliedAt, ZoneOffset.UTC)
        try {
            val first = handOver(request, key = key).then().statusCode(201).extract().jsonPath()
            val replay = handOver(request, key = key).then().statusCode(201).extract().jsonPath()

            assertThat(first.getString("suppliedAt")).isEqualTo(expected.toString())
            assertThat(first.getString("retainUntil")).isEqualTo(expected.plusSeconds(2557 * 86400).toString())
            assertThat(replay.getMap<String, Any>("")).isEqualTo(first.getMap<String, Any>(""))
            assertThat(documentCount(request)).isEqualTo(1)
            assertStoredTimestamps(request, expected, expected.plusSeconds(2557 * 86400))
        } finally {
            real.clock = Clock.systemUTC()
        }
    }

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `expired reservation after replay-save failure recovers the same document`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val key = UUID.randomUUID().toString()
        val real = ClientProxy.unwrap(idempotencyStore) as RedisIdempotencyStore
        val failingOnce = mockk<RedisIdempotencyStore>(relaxed = true)
        var saves = 0
        coEvery { failingOnce.reserve(any(), any(), any(), any()) } coAnswers {
            real.reserve(arg(0), arg(1), arg(2), arg(3))
        }
        coEvery { failingOnce.save(any(), any(), any(), any(), any(), any()) } coAnswers {
            if (++saves == 1) error("forced save failure")
            real.save(arg(0), arg(1), arg(2), arg(3), arg(4), arg(5))
        }
        QuarkusMock.installMockForType(failingOnce, IdempotencyStore::class.java)

        assertThat(handOver(request, key = key).statusCode).isEqualTo(422)
        assertThat(documentCount(request)).isEqualTo(1)
        val documentId = db.query("SELECT id FROM protected_account_client_documents WHERE request_id = ?", request)
        val scope = IdempotencyScope("account-protected-client-document", "front-op")
        assertThat(redis.key().del("idempotency:" + scope.storeKey(key)).await().indefinitely()).isEqualTo(1)

        val retry = handOver(request, key = key).then().statusCode(201).extract().jsonPath()
        assertThat(retry.getString("id")).isEqualTo(documentId)
        assertThat(documentCount(request)).isEqualTo(1)
        val replay = handOver(request, key = key).then().statusCode(201).extract().jsonPath()
        assertThat(replay.getMap<String, Any>("")).isEqualTo(retry.getMap<String, Any>(""))
    }

    private fun assertStoredTimestamps(request: UUID, suppliedAt: Instant, retainUntil: Instant) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT supplied_at, retain_until FROM protected_account_client_documents WHERE request_id = ?",
            ).use { statement ->
                statement.setObject(1, request)
                statement.executeQuery().use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getObject(1, OffsetDateTime::class.java).toInstant()).isEqualTo(suppliedAt)
                    assertThat(rows.getObject(2, OffsetDateTime::class.java).toInstant()).isEqualTo(retainUntil)
                }
            }
        }
    }

    private fun documentCount(request: UUID) = checkNotNull(
        db.query("SELECT count(*) FROM protected_account_client_documents WHERE request_id = ?", request),
    ).toInt()

    @Test
    @TestSecurity(user = "front-op", roles = [OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `hand-over guards - unknown request, bad type, oversize, missing key, append-only table`() {
        handOver(UUID.randomUUID()).then().statusCode(404)
        val request = db.seedPending(UUID.randomUUID(), today)
        handOver(request, contentType = "text/html").then().statusCode(400)
        handOver(request, content = ByteArray(5 * 1024 * 1024 + 1)).then().statusCode(400)
        given().contentType(ContentType.JSON).body(docBody()).post(docPath(request)).then().statusCode(400)
        assertThat(db.query("SELECT count(*) FROM protected_account_client_documents WHERE request_id = ?", request))
            .isEqualTo("0")

        handOver(request).then().statusCode(201)
        assertThatThrownBy {
            db.sql("UPDATE protected_account_client_documents SET reference = 'x' WHERE request_id = ?", request)
        }.hasMessageContaining("append-only")
        assertThatThrownBy {
            db.sql("DELETE FROM protected_account_client_documents WHERE request_id = ?", request)
        }.hasMessageContaining("append-only")
    }

    private fun snapshot(request: UUID): String? = db.query(
        "SELECT concat_ws('|', status, operational_due_by, due_by, escalation_reason, escalated_at, " +
            "court_notice_source_message_id, court_notice_verification, version) " +
            "FROM protected_account_requests WHERE id = ?",
        request,
    )

    private fun docPath(request: UUID) = "${ProtectedAccountApiIT.PATH}/$request/client-documents"

    private fun docBody(contentType: String = "application/pdf", content: ByteArray = PDF) = mapOf(
        "kind" to "COURT_LETTER_COPY",
        "reference" to "branch-handover-1",
        "fileName" to "letter.pdf",
        "contentType" to contentType,
        "contentBase64" to Base64.getEncoder().encodeToString(content),
    )

    private fun handOver(
        request: UUID,
        contentType: String = "application/pdf",
        content: ByteArray = PDF,
        key: String = UUID.randomUUID().toString(),
    ) = given().header("Idempotency-Key", key).contentType(ContentType.JSON)
        .body(docBody(contentType, content)).post(docPath(request))

    companion object {
        const val OPERATOR = "ROLE_OPERATOR"
        const val UI = "openbank-admin-ui"
        val PDF = "%PDF-1.4 test".toByteArray()
    }
}
