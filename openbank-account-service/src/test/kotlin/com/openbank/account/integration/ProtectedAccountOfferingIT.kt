// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.APPROVER
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.PATH
import com.openbank.account.integration.ProtectedAccountApiIT.Companion.UI
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/**
 * Which catalog offering a protected account opens under (ADR-0405 D6): exactly one, pinned, or
 * nothing opens; and an interrupted opening finishes on the account and pin it already has.
 * Shares [ProtectedAccountApiIT]'s profile, so both classes run against one application.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.Profile::class)
class ProtectedAccountOfferingIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var courtNotices: VerifiedCourtNotice

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @BeforeEach
    fun verifiedNotice() {
        courtNotices.result = NoticeVerification.VERIFIED
        courtNotices.evidenceVersion = TEST_EVIDENCE_VERSION
        resetCatalog()
    }

    @AfterEach
    fun resetCatalog() {
        TestQualifyingOfferingPort.mode = TestQualifyingOfferingPort.Mode.ONE
        TestProductCatalogPort.mode = TestProductCatalogPort.Mode.PUBLISHED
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
    fun `approval opens under the single qualifying v2 offering and pins its revision without the v1 lookup`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        // ADR-0405 D6: the v1 product lookup is not consulted; making it unreachable proves it.
        TestProductCatalogPort.mode = TestProductCatalogPort.Mode.CATALOG_UNREACHABLE

        val done = approver().post("$PATH/$id/proposal/approve").then().statusCode(200).extract().jsonPath()

        assertThat(done.getString("status")).isEqualTo("ESTABLISHED")
        val account = UUID.fromString(done.getString("accountId"))
        val offering = TestQualifyingOfferingPort.ONE_OFFERING
        assertThat(db.query("SELECT product_id FROM accounts WHERE id = ?", account))
            .isEqualTo(offering.revision.offeringId.toString())
        assertThat(db.query("SELECT currency_code FROM accounts WHERE id = ?", account)).isEqualTo(offering.currency)
        assertThat(db.query("SELECT product_revision_id FROM accounts WHERE id = ?", account))
            .isEqualTo(offering.revision.revisionId.toString())
        assertThat(db.query("SELECT product_revision_number FROM accounts WHERE id = ?", account)).isEqualTo("3")
        assertThat(db.query("SELECT product_revision_product_code FROM accounts WHERE id = ?", account))
            .isEqualTo("CZ_PROTECTED_ACCOUNT")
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
    fun `two qualifying offerings fail closed and open nothing`() {
        val party = UUID.randomUUID()
        val id = db.seedPending(party, today)
        TestQualifyingOfferingPort.mode = TestQualifyingOfferingPort.Mode.TWO

        approver().post("$PATH/$id/proposal/approve").then().statusCode(409)
            .body("code", equalTo("PROTECTED_ACCOUNT_PRODUCT_NOT_UNIQUE"))

        assertThat(db.status(id)).isNotEqualTo("ESTABLISHED")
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
    fun `no qualifying offering or no catalog answer fails closed and opens nothing`() {
        for ((mode, status, code) in listOf(
            Triple(TestQualifyingOfferingPort.Mode.NONE, 409, "PROTECTED_ACCOUNT_PRODUCT_NOT_UNIQUE"),
            Triple(TestQualifyingOfferingPort.Mode.UNAVAILABLE, 503, "PRODUCT_CATALOG_UNAVAILABLE"),
        )) {
            val party = UUID.randomUUID()
            val id = db.seedPending(party, today)
            TestQualifyingOfferingPort.mode = mode

            approver().post("$PATH/$id/proposal/approve").then().statusCode(status)
                .body("code", equalTo(code))
                .header("Retry-After", if (status == 503) equalTo("30") else nullValue())

            assertThat(db.status(id)).describedAs(mode.name).isNotEqualTo("ESTABLISHED")
            assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("0")
        }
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
    fun `an opening interrupted before it was recorded finishes on its own account and pin`() {
        for (mode in listOf(
            TestQualifyingOfferingPort.Mode.TWO,
            TestQualifyingOfferingPort.Mode.DIFFERENT,
            TestQualifyingOfferingPort.Mode.UNAVAILABLE,
        )) {
            val party = UUID.randomUUID()
            val id = db.seedPending(party, today)
            TestQualifyingOfferingPort.mode = TestQualifyingOfferingPort.Mode.ONE
            val opened = approver().post("$PATH/$id/proposal/approve").then().statusCode(200)
                .extract().jsonPath().getString("accountId")
            val pin = db.query(PIN, UUID.fromString(opened))
            // The state a process leaves when it dies between the opening and recordOpenedAccount.
            db.sql(
                "UPDATE protected_account_requests SET status = 'OPENING', opened_account_id = NULL, " +
                    "account_id = NULL, established_on = NULL WHERE id = ?",
                id,
            )
            TestQualifyingOfferingPort.mode = mode

            val resumed = approver().post("$PATH/$id/proposal/approve").then()

            assertThat(resumed.extract().statusCode()).describedAs(mode.name).isEqualTo(200)
            assertThat(resumed.extract().jsonPath().getString("accountId")).describedAs(mode.name).isEqualTo(opened)
            assertThat(db.status(id)).isEqualTo("ESTABLISHED")
            assertThat(db.query(PIN, UUID.fromString(opened))).isEqualTo(pin)
            assertThat(pin).startsWith(TestQualifyingOfferingPort.REVISION_ID.toString())
            assertThat(db.query("SELECT count(*) FROM accounts WHERE party_id = ?", party)).isEqualTo("1")
        }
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
    fun `a stored key without this request's fingerprint is refused even for the debtor's own account`() {
        for (hash in listOf(null, "f".repeat(64))) {
            val party = UUID.randomUUID()
            val id = db.seedPending(party, today)
            db.sql(
                "INSERT INTO account_idempotency (idempotency_key, account_id, request_hash, created_at) " +
                    "VALUES (?, ?, ?, now())",
                "protected-account:$id",
                db.seedAccount(party),
                hash,
            )

            approver().post("$PATH/$id/proposal/approve").then().statusCode(422)

            assertThat(db.query("SELECT opened_account_id FROM protected_account_requests WHERE id = ?", id)).isNull()
        }
    }

    private fun approver(): RequestSpecification = given().header("Idempotency-Key", UUID.randomUUID().toString())

    private companion object {
        const val PIN = "SELECT concat_ws('|', product_revision_id, product_revision_number, product_offering_id, " +
            "product_revision_pinned_at) FROM accounts WHERE id = ?"
    }
}
