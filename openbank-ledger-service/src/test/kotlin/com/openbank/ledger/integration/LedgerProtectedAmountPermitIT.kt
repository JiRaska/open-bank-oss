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
import org.junit.jupiter.api.Test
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
    fun `unknown account is 404 and a permit without its facts is 400`() {
        given().get("/api/v1/ledger/restrictions/accounts/${UUID.randomUUID()}").then().statusCode(404)
        given().contentType(ContentType.JSON).body(mapOf("accountId" to pocket))
            .post("/api/v1/ledger/restrictions/permits").then().statusCode(400)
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

    private fun permit(posting: Map<String, Any?>, amount: String, revision: Long) =
        given().contentType(ContentType.JSON).body(
            mapOf(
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
            ),
        ).post("/api/v1/ledger/restrictions/permits").then()

    private fun postJournal(posting: Map<String, Any?>) =
        given().contentType(ContentType.JSON).body(posting).post("/api/v1/journals").then()

    private companion object {
        const val GL = "a0000000-0000-0000-0000-000000000002"
    }
}
