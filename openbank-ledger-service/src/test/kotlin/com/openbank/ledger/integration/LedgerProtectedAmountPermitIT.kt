// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Acceptance for Balance-funded permits with LEGAL enforcement ON, through the real REST surface
 * Balance calls (GET restriction account, POST permit) and the real journal endpoint: a debtor
 * debit Balance approved within the protected amount books; one Balance refused (so no permit was
 * requested) is refused by the fence; a creditor remittance books only through its permit.
 */
@QuarkusTest
@TestProfile(LedgerRestrictionFenceIT.LegalEnforcementOn::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestSecurity(user = "service-account-openbank-balance-it", roles = ["ROLE_API"])
class LedgerProtectedAmountPermitIT {
    private val pocket = UUID.randomUUID()
    private val shop = UUID.randomUUID()
    private val creditor = UUID.randomUUID()

    @Test
    fun `protected debit books with its permit, an unpermitted one is refused, the remittance uses its permit`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")

        // Debtor withdrawal within the protected amount: Balance approved it and requested a permit.
        val withdrawal = posting("14580.00", shop)
        permit(withdrawal, "14580.00", revision).statusCode(200)
        postJournal(withdrawal).statusCode(201)

        // Above the protected amount Balance refuses, so no permit exists: the fence refuses.
        postJournal(posting("1.00", shop)).statusCode(409)

        // Creditor remittance: only through its own permit, and the permit is single-use.
        val remittance = posting("5420.00", creditor)
        postJournal(remittance).statusCode(409)
        permit(remittance, "5420.00", revision).statusCode(200)
        postJournal(remittance).statusCode(201)
        postJournal(remittance + ("idempotencyKey" to UUID.randomUUID().toString())).statusCode(409)
        assertThat(revoke(remittance)).isEqualTo("BOOKED")
        assertThat(revoke(posting("1.00", shop))).isEqualTo("NONE")
        val unused = posting("10.00", shop)
        permit(unused, "10.00", revision).statusCode(200)
        // Still claimable: not revocable yet.
        assertThat(revoke(unused)).isEqualTo("OPEN")
        expire(unused)
        assertThat(revoke(unused)).isEqualTo("REVOKED")
        assertThat(revoke(unused)).isEqualTo("REVOKED")
        postJournal(unused).statusCode(409)
    }

    @Test
    fun `a revoked permit can never be claimed, even before its expiry passes in the fence`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("10.00", shop)
        permit(p, "10.00", revision).statusCode(200)
        expire(p)
        assertThat(revoke(p)).isEqualTo("REVOKED")
        // Undo only the expiry: a revoked permit stays unclaimable while otherwise valid.
        sql(
            "ALTER TABLE ledger_restriction_permit DISABLE TRIGGER ledger_restriction_permit_guard",
            "UPDATE ledger_restriction_permit SET valid_until = now() + interval '1 hour' " +
                "WHERE transaction_id = '${p["transactionId"]}'",
            "ALTER TABLE ledger_restriction_permit ENABLE TRIGGER ledger_restriction_permit_guard",
        )
        postJournal(p).statusCode(409)
    }

    @Test
    fun `a permit whose amount differs from the posting, or at a stale revision, is refused`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("100.00", shop)
        permit(p, "99.00", revision).statusCode(409)
        permit(p, "100.00", revision + 1).statusCode(409)
    }

    @Test
    fun `unknown account reads as not enrolled and a request without its facts is 400`() {
        given().get("/api/v1/ledger/restrictions/accounts/${UUID.randomUUID()}").then().statusCode(200)
            .body("enrolled", equalTo(false))
        val transactionId = UUID.randomUUID()
        given().contentType(ContentType.JSON).header("Idempotency-Key", transactionId.toString())
            .post("/api/v1/ledger/restrictions/permits/$transactionId/revocation?accountId=$pocket")
            .then().statusCode(400)
        given().contentType(ContentType.JSON).header("Idempotency-Key", "request-key")
            .body(mapOf("accountId" to pocket))
            .post("/api/v1/ledger/restrictions/permits").then().statusCode(400)
    }

    @Test
    fun `permit POSTs require their stable idempotency keys`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("1.00", shop)
        permit(p, "1.00", revision, key = "wrong").statusCode(400)
        given().contentType(ContentType.JSON).body(permitBody(p, "1.00", revision))
            .post("/api/v1/ledger/restrictions/permits").then().statusCode(400)
        permit(p, "1.00", revision).statusCode(200)
        revokeRequest(p, key = "wrong").statusCode(400)
        given().contentType(ContentType.JSON)
            .post("/api/v1/ledger/restrictions/permits/${p["transactionId"]}/revocation?accountId=$pocket&currency=CZK")
            .then().statusCode(400)
        assertThat(revoke(p)).isEqualTo("OPEN")
    }

    @Test
    fun `a NONE release forbids a later permit for the same forward posting`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val released = posting("10.00", shop)
        assertThat(revoke(released)).isEqualTo("NONE")

        permit(released, "10.00", revision).statusCode(409).body("issued", equalTo(false))
        postJournal(released).statusCode(409)
    }

    @Test
    fun `a REVOKED release forbids issuance even at a newer account revision`() {
        val id = UUID.randomUUID()
        enroll(id, revision = 1)
        val firstRevision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val released = posting("10.00", shop)
        permit(released, "10.00", firstRevision).statusCode(200)
        expire(released)
        assertThat(revoke(released)).isEqualTo("REVOKED")
        enroll(id, revision = 2, sha = "b")
        val secondRevision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        assertThat(secondRevision).isGreaterThan(firstRevision)

        permit(released, "10.00", secondRevision).statusCode(409).body("issued", equalTo(false))
        postJournal(released).statusCode(409)
    }

    @Test
    fun `an expired forward permit cannot be reissued at a newer account revision`() {
        val id = UUID.randomUUID()
        enroll(id, revision = 1)
        val firstRevision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("10.00", shop)
        permit(p, "10.00", firstRevision).statusCode(200)
        expire(p)
        enroll(id, revision = 2, sha = "b")
        val secondRevision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        assertThat(secondRevision).isGreaterThan(firstRevision)

        permit(p, "10.00", secondRevision).statusCode(409).body("issued", equalTo(false))
        postJournal(p).statusCode(409)
    }

    @Test
    fun `revocation uses one timestamp at the permit expiry boundary`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("10.00", shop)
        permit(p, "10.00", revision).statusCode(200)
        sql(
            "ALTER TABLE ledger_restriction_permit DISABLE TRIGGER ledger_restriction_permit_guard",
            "UPDATE ledger_restriction_permit SET valid_until = clock_timestamp() + interval '500 milliseconds' " +
                "WHERE transaction_id = '${p["transactionId"]}'",
            "ALTER TABLE ledger_restriction_permit ENABLE TRIGGER ledger_restriction_permit_guard",
            "CREATE FUNCTION pause_v55_revocation_boundary() RETURNS trigger LANGUAGE plpgsql AS \$\$ " +
                "BEGIN PERFORM pg_sleep(1.2); RETURN NULL; END; \$\$",
            "CREATE TRIGGER pause_v55_revocation_boundary AFTER UPDATE ON ledger_restriction_permit " +
                "FOR EACH STATEMENT EXECUTE FUNCTION pause_v55_revocation_boundary()",
        )
        try {
            assertThat(revoke(p)).isEqualTo("OPEN")
            assertNotRevoked(p)
        } finally {
            sql(
                "DROP TRIGGER IF EXISTS pause_v55_revocation_boundary ON ledger_restriction_permit",
                "DROP FUNCTION IF EXISTS pause_v55_revocation_boundary()",
            )
        }
    }

    @Test
    fun `idempotent replay compares the stored expiry at microsecond precision`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("10.00", shop)
        val expiry = Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MICROS).plusNanos(999)
        val original = permitBody(p, "10.00", revision, expiry)
        permit(original).statusCode(200).body("issued", equalTo(true))

        // A different sub-microsecond spelling stores the same PostgreSQL timestamp and replays.
        permit(original + ("expiresAt" to expiry.truncatedTo(ChronoUnit.MICROS).toString()))
            .statusCode(200).body("issued", equalTo(true))
        permit(original + ("expiresAt" to expiry.plus(1, ChronoUnit.MICROS).toString()))
            .statusCode(409).body("issued", equalTo(false))
        assertThat(storedExpiry(p)).isEqualTo(expiry.truncatedTo(ChronoUnit.MICROS))
    }

    @Test
    fun `an expired permit cannot be revived by replaying its key with a future expiry`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val p = posting("10.00", shop)
        val original = permitBody(p, "10.00", revision)
        permit(original).statusCode(200)
        expire(p)
        val expired = storedExpiry(p)

        permit(original + ("expiresAt" to Instant.now().plusSeconds(600).toString()))
            .statusCode(409).body("issued", equalTo(false))
        assertThat(storedExpiry(p)).isEqualTo(expired)
        postJournal(p).statusCode(409)
    }

    private fun assertNotRevoked(posting: Map<String, Any?>) = connection().use { db ->
        db.prepareStatement(
            "SELECT revoked_at FROM ledger_restriction_permit WHERE transaction_id = ?",
        ).use {
            it.setObject(1, UUID.fromString(posting["transactionId"].toString()))
            it.executeQuery().use { rows ->
                check(rows.next())
                assertThat(rows.getObject(1)).isNull()
            }
        }
    }

    private fun storedExpiry(posting: Map<String, Any?>): Instant = connection().use { db ->
        db.prepareStatement("SELECT valid_until FROM ledger_restriction_permit WHERE transaction_id = ?").use {
            it.setObject(1, UUID.fromString(posting["transactionId"].toString()))
            it.executeQuery().use { rows ->
                check(rows.next())
                rows.getObject(1, OffsetDateTime::class.java).toInstant()
            }
        }
    }

    private fun connection() = ConfigProvider.getConfig().let { config ->
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun enroll(id: UUID = UUID.randomUUID(), revision: Long = 1, sha: String = "a") {
        given().contentType(ContentType.JSON).body(
            mapOf(
                "schemaVersion" to 1,
                "revision" to revision,
                "source" to "LEGAL",
                "scope" to mapOf("type" to "POCKET", "id" to pocket, "currency" to "CZK"),
                "legalKind" to "ENFORCEMENT",
                "disposition" to "HOLD",
                "amount" to mapOf("type" to "LIMITED", "value" to "10000.00", "currency" to "CZK"),
                "tippingOff" to "NONE",
                "contentSha256" to sha.repeat(64),
            ),
        ).put("/api/v1/ledger/restrictions/$id").then().statusCode(200)
    }

    private fun posting(amount: String, to: UUID): Map<String, Any?> {
        val tx = UUID.randomUUID()
        val today = LocalDate.now().toString()
        fun leg(side: String, sub: UUID) = mapOf(
            "glAccountId" to GL,
            "side" to side,
            "amount" to amount,
            "currencyCode" to "CZK",
            "baseAmount" to amount,
            "baseCurrencyCode" to "CZK",
            "subAccountId" to sub.toString(),
        )
        return mapOf(
            "idempotencyKey" to tx.toString(),
            "transactionId" to tx.toString(),
            "entryDate" to today,
            "valueDate" to today,
            "description" to "protected amount acceptance",
            "createdBy" to UUID.randomUUID().toString(),
            "lines" to listOf(leg("DEBIT", pocket), leg("CREDIT", to)),
        )
    }

    private fun permit(
        posting: Map<String, Any?>,
        amount: String,
        revision: Long,
        key: String = posting["idempotencyKey"].toString(),
    ) = permit(permitBody(posting, amount, revision), key)

    private fun permit(body: Map<String, Any?>, key: String = body["transactionId"].toString()) =
        given().contentType(ContentType.JSON).header("Idempotency-Key", key)
            .body(body).post("/api/v1/ledger/restrictions/permits").then()

    private fun permitBody(
        posting: Map<String, Any?>,
        amount: String,
        revision: Long,
        expiry: Instant = Instant.now().plusSeconds(300),
    ) = mapOf(
        "accountId" to pocket,
        "currency" to "CZK",
        "amount" to amount,
        "transactionId" to posting["transactionId"],
        "accountRevision" to revision,
        "verificationRef" to UUID.randomUUID(),
        "actorPartyId" to UUID.randomUUID(),
        "reservationRef" to UUID.randomUUID(),
        "expiresAt" to expiry.toString(),
        "posting" to posting,
    )

    private fun sql(vararg statements: String) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { db -> statements.forEach { stmt -> db.createStatement().use { it.execute(stmt) } } }
    }

    private fun revoke(posting: Map<String, Any?>): String =
        revokeRequest(posting).statusCode(200).extract().jsonPath().getString("outcome")

    private fun revokeRequest(posting: Map<String, Any?>, key: String = posting["transactionId"].toString()) =
        given().contentType(ContentType.JSON).header("Idempotency-Key", key)
            .post(
                "/api/v1/ledger/restrictions/permits/${posting["transactionId"]}/revocation?accountId=$pocket&currency=CZK",
            ).then()

    private fun expire(posting: Map<String, Any?>) = sql(
        "ALTER TABLE ledger_restriction_permit DISABLE TRIGGER ledger_restriction_permit_guard",
        "UPDATE ledger_restriction_permit SET valid_until = now() - interval '1 day' " +
            "WHERE transaction_id = '${posting["transactionId"]}'",
        "ALTER TABLE ledger_restriction_permit ENABLE TRIGGER ledger_restriction_permit_guard",
    )

    private fun postJournal(posting: Map<String, Any?>) =
        given().contentType(ContentType.JSON).body(posting).post("/api/v1/journals").then()

    private companion object {
        const val GL = "a0000000-0000-0000-0000-000000000002"
    }
}
