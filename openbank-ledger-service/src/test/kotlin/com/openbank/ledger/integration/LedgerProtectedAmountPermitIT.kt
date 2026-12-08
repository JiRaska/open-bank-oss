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

    private fun enroll() {
        given().contentType(ContentType.JSON).body(
            mapOf(
                "schemaVersion" to 1,
                "revision" to 1,
                "source" to "LEGAL",
                "scope" to mapOf("type" to "POCKET", "id" to pocket, "currency" to "CZK"),
                "legalKind" to "ENFORCEMENT",
                "disposition" to "HOLD",
                "amount" to mapOf("type" to "LIMITED", "value" to "10000.00", "currency" to "CZK"),
                "tippingOff" to "NONE",
                "contentSha256" to "a".repeat(64),
            ),
        ).put("/api/v1/ledger/restrictions/${UUID.randomUUID()}").then().statusCode(200)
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
    ) = given().contentType(ContentType.JSON).header("Idempotency-Key", key)
        .body(permitBody(posting, amount, revision)).post("/api/v1/ledger/restrictions/permits").then()

    private fun permitBody(posting: Map<String, Any?>, amount: String, revision: Long) = mapOf(
        "accountId" to pocket,
        "currency" to "CZK",
        "amount" to amount,
        "transactionId" to posting["transactionId"],
        "accountRevision" to revision,
        "verificationRef" to UUID.randomUUID(),
        "actorPartyId" to UUID.randomUUID(),
        "reservationRef" to UUID.randomUUID(),
        "expiresAt" to Instant.now().plusSeconds(300).toString(),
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
