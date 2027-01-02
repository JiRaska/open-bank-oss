// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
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
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/**
 * Drives the REAL scheduler (a direct call would supply the Vert.x context the scheduler must
 * create itself): after a tick the five treasury instruments and the eight DPS/DIP strategy
 * offerings exist, each with exactly one DRAFT revision and none published (ADR-0341: seeding must
 * not make a revision pinnable without a human checker).
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_catalog_reference_seed")],
    restrictToAnnotatedClass = true,
)
@TestProfile(CatalogReferenceOfferingSeederIT.FastSeedProfile::class)
class CatalogReferenceOfferingSeederIT {
    @Inject
    lateinit var dataSource: DataSource

    class FastSeedProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.catalog.deposit-definitions" to "/catalog-seeds/banking/deposits-test.json",
            "openbank.catalog.loan-definitions" to "/catalog-seeds/banking/loans-test.json",
            "openbank.catalog.reference-offering-seed-interval" to "1s",
            "openbank.catalog.reference-offering-seed-initial-delay" to "0s",
        )
    }

    @Test
    fun `scheduled seeding creates treasury, pension and protected-account offerings as drafts only`() {
        val deadline = System.nanoTime() + BUDGET_NANOS
        var rows = offeringStates()
        while (rows.size < EXPECTED_OFFERINGS && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            rows = offeringStates()
        }
        assertThat(rows.keys).contains(
            "TREASURY_MM_PLACEMENT",
            "TREASURY_MM_BORROWING",
            "TREASURY_CNB_DEPOSIT_FACILITY",
            "TREASURY_CNB_LOMBARD",
            "TREASURY_FX_SPOT",
            "CZ_DPS_CONSERVATIVE",
            "CZ_DIP_LIFECYCLE",
            "CZ_PROTECTED_ACCOUNT",
        )
        assertThat(rows.keys.filter { it.startsWith("TREASURY_") }).hasSize(TREASURY_COUNT)
        assertThat(rows.keys.filter { it.startsWith("CZ_D") }).hasSize(PENSION_COUNT)
        assertThat(rows.values).allMatch { it == listOf("DRAFT") }
    }

    @Test
    fun `a second pass seeds nothing and does not duplicate`() {
        Thread.sleep(SETTLE_MILLIS)
        val first = offeringStates()
        Thread.sleep(SETTLE_MILLIS)
        assertThat(offeringStates()).isEqualTo(first)
    }

    @Test
    @TestSecurity(user = "test-deposit-checker", roles = ["ROLE_OPERATOR"])
    fun `file seeded deposit has one identity across the account and revision reads after approval`() {
        val productId = UUID.fromString("e1237e4f-b065-3bf3-a579-d3f98893a9f2")
        val deadline = System.nanoTime() + BUDGET_NANOS
        var draft = depositDraft()
        while (draft == null && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            draft = depositDraft()
        }
        val (offeringId, revisionId) = requireNotNull(draft)
        val productPath = "/api/v1/products/$productId"
        val revisionPath = "/api/v2/legacy-products/$productId/published-revision"

        given().get(productPath).then().statusCode(404)
        given().get(revisionPath).then().statusCode(404)
        given().get("/api/v2/offerings/$offeringId").then().statusCode(200)
            .body("specificationId", equalTo(productId.toString()))

        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"independent fixed deposit approval"}""")
            .post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
            .then().statusCode(200).body("state", equalTo("PUBLISHED"))

        given().get(productPath).then().statusCode(200)
            .body("id", equalTo(productId.toString()))
            .body("status", equalTo("ACTIVE"))
            .body("currency", equalTo("EUR"))
        val published = given().get(revisionPath).then().statusCode(200)
            .body("id", equalTo(revisionId))
            .body("offeringId", equalTo(offeringId))
            .body("content.attributes.interest.annualRate", equalTo("0.025"))
            .body("content.prices[0].code", equalTo("MAINT"))
            .extract().jsonPath()
        assertThat(published.getString("content.prices[0].value").toBigDecimal()).isEqualByComparingTo("2.00")
    }

    @Test
    @TestSecurity(user = "test-deposit-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "u-deposit-checker"),
            Claim(key = "preferred_username", value = "test-deposit-checker"),
        ],
    )
    fun `file seeded product IR is signed by a human checker and becomes openable`() {
        val deadline = System.nanoTime() + BUDGET_NANOS
        var draft = depositDraft("DECLARATIVE_IR_SAVINGS_TEST")
        while (draft == null && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            draft = depositDraft("DECLARATIVE_IR_SAVINGS_TEST")
        }
        val (offeringId, revisionId) = requireNotNull(draft)

        given().get("/api/v2/offerings/$offeringId/revisions/$revisionId").then().statusCode(200)
            .body("content.behaviour.productCode", equalTo("DECLARATIVE_IR_SAVINGS_TEST"))
            .body("content.behaviour.interest.rate", equalTo("0.0300000000"))
            .body("makerId", equalTo("system:trusted-pack-seeder"))
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"plain publish must refuse product IR"}""")
            .post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
            .then().statusCode(409)

        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"approved synthetic savings behaviour"}""")
            .post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir")
            .then().log().ifValidationFails().statusCode(200).body("state", equalTo("PUBLISHED"))

        // The two reads account-service makes before it pins a revision.
        val productId = UUID.nameUUIDFromBytes("declarative-deposit:DECLARATIVE_IR_SAVINGS_TEST".toByteArray())
        given().get("/api/v1/products/$productId").then().statusCode(200)
            .body("status", equalTo("ACTIVE"))
            .body("currency", equalTo("CZK"))
        given().get("/api/v2/legacy-products/$productId/published-revision").then().statusCode(200)
            .body("id", equalTo(revisionId))
            .body("content.behaviour.productCode", equalTo("DECLARATIVE_IR_SAVINGS_TEST"))
            .body("irSignature.revisionHash", notNullValue())
    }

    @Test
    @TestSecurity(user = "test-loan-checker", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "u-loan-checker"),
            Claim(key = "preferred_username", value = "test-loan-checker"),
        ],
    )
    fun `file seeded loan passes the publish gate and carries what lending pins`() {
        val deadline = System.nanoTime() + BUDGET_NANOS
        var draft = depositDraft("DECLARATIVE_IR_LOAN_TEST")
        while (draft == null && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            draft = depositDraft("DECLARATIVE_IR_LOAN_TEST")
        }
        val (offeringId, revisionId) = requireNotNull(draft)

        given().get("/api/v2/products/$offeringId").then().statusCode(404)
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"approved synthetic loan behaviour"}""")
            .post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir")
            .then().log().ifValidationFails().statusCode(200).body("state", equalTo("PUBLISHED"))

        // The read lending makes when an application names the offering.
        given().get("/api/v2/products/$offeringId").then().statusCode(200)
            .body("id", equalTo(revisionId))
            .body("number", equalTo(1))
            .body("schemaRef.id", equalTo("org.openbank.banking.loan"))
            .body("contentHash", notNullValue())
            .body("marketCountries", equalTo(listOf("CZ")))
            .body("content.attributes.nominalAnnualRate", equalTo("0.06"))
            .body("content.attributes.tenorMonths", equalTo(12))
            .body("content.behaviour.productCode", equalTo("DECLARATIVE_IR_LOAN_TEST"))
            .body("content.behaviour.irVersion", equalTo(2))
            .body("irSignature.revisionHash", notNullValue())
    }

    private fun depositDraft(code: String = "DECLARATIVE_SAVINGS_TEST"): Pair<String, String>? =
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT o.id, r.id FROM catalog_offerings o JOIN catalog_revisions r ON r.offering_id = o.id " +
                    "WHERE o.code = ? AND r.state = 'DRAFT'",
            ).use { statement ->
                statement.setString(1, code)
                statement.executeQuery().use(::readDepositDraft)
            }
        }

    private fun readDepositDraft(rows: java.sql.ResultSet): Pair<String, String>? =
        if (rows.next()) rows.getString(1) to rows.getString(2) else null

    private fun offeringStates(): Map<String, List<String>> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT o.code, r.state FROM catalog_offerings o JOIN catalog_revisions r ON r.offering_id = o.id " +
                "WHERE o.code LIKE 'TREASURY\\_%' OR o.code LIKE 'CZ\\_D%' OR o.code = 'CZ_PROTECTED_ACCOUNT' ORDER BY o.code, r.revision_no",
        ).use { statement ->
            statement.executeQuery().use { rows ->
                buildMap<String, MutableList<String>> {
                    while (rows.next()) getOrPut(rows.getString(1)) { mutableListOf() }.add(rows.getString(2))
                }
            }
        }
    }

    private companion object {
        const val TREASURY_COUNT = 5
        const val PENSION_COUNT = 8
        const val PROTECTED_ACCOUNT_COUNT = 1 // ADR-0405
        const val EXPECTED_OFFERINGS = TREASURY_COUNT + PENSION_COUNT + PROTECTED_ACCOUNT_COUNT
        const val BUDGET_NANOS = 60_000_000_000L
        const val POLL_MILLIS = 250L
        const val SETTLE_MILLIS = 2_500L
    }
}
