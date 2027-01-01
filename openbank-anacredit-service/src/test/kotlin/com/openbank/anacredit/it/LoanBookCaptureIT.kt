// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.it

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItem
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/** A month's loan book from the three sources over HTTP, through Postgres, to the return (#9890). */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@QuarkusTestResource(SourceStubs::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "reporting-officer", roles = ["ROLE_OPERATOR"])
class LoanBookCaptureIT {
    private val companyLoan = UUID.randomUUID().toString()
    private val personLoan = UUID.randomUUID().toString()

    @BeforeEach
    fun `one company loan and one household loan`() {
        sql("DELETE FROM loan_exposure; DELETE FROM loan_exposure_capture; DELETE FROM loan_exposure_facts")
        SourceStubs.lendingUp = true
        SourceStubs.loans.clear()
        SourceStubs.loans += SourceStubs.loan(companyLoan, SourceStubs.COMPANY, "STAGE_3")
        SourceStubs.loans += SourceStubs.loan(personLoan, SourceStubs.PERSON, null)
    }

    private fun sql(statement: String) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c -> c.createStatement().use { it.execute(statement) } }
    }

    private fun fact(loan: String, kind: String, at: String) = sql(
        """INSERT INTO loan_exposure_facts (event_id, source_reference, loan_id, effective_at, payload)
            VALUES ('${UUID.randomUUID()}', '${UUID.randomUUID()}', '$loan', '$at',
            '{"kind":"$kind","partyId":"${SourceStubs.COMPANY}","currency":"CZK"}')""",
    )

    private fun capture(date: String) = given().post("$PATH/loan-captures/$date").then()
    private fun report(date: String) = given().get("$PATH/returns/$date").then().statusCode(200)

    @Test
    fun `the captured month is reported and a later month does not change it`() {
        capture(AUGUST).statusCode(201).body("status", equalTo("COMPLETE")).body("loanExposureCount", equalTo(2))

        report(AUGUST)
            .body("records.instrumentId", hasItem(companyLoan))
            .body("records.find { it.instrumentId == '$companyLoan' }.defaultStatus", equalTo("DEFAULT"))
            .body("records.find { it.instrumentId == '$companyLoan' }.arrearsAmount", equalTo(42500.25f))
            .body("exclusions.find { it.instrumentId == '$personLoan' }.reason", equalTo("HOUSEHOLD_OUT_OF_SCOPE"))
            .body("loanCoverage.status", equalTo("COMPLETE"))

        SourceStubs.loans.clear()
        capture(SEPTEMBER).statusCode(201).body("loanBookCount", equalTo(0))
        capture(AUGUST).statusCode(200).body("loanExposureCount", equalTo(2))
        report(AUGUST).body("records.instrumentId", hasItem(companyLoan))
        report("2026-07-31").body("loanCoverage.status", equalTo("NOT_CAPTURED"))
    }

    @Test
    fun `a missing assessment is named, and the next capture completes the month`() {
        SourceStubs.loans[0] = SourceStubs.loan(companyLoan, SourceStubs.COMPANY, null)
        capture(AUGUST).statusCode(201).body("status", equalTo("INCOMPLETE"))
        report(AUGUST)
            .body("loanCoverage.unresolved.instrumentId", equalTo(listOf(companyLoan)))
            .body("loanCoverage.unresolved[0].missing", equalTo(listOf("DEFAULT_STATUS")))

        SourceStubs.loans[0] = SourceStubs.loan(companyLoan, SourceStubs.COMPANY, "STAGE_1")
        capture(AUGUST).statusCode(201).body("status", equalTo("COMPLETE"))
    }

    @Test
    fun `facts reveal the loans that were open at the date and have left the book`() {
        val endedLater = UUID.randomUUID().toString()
        val olderThanFacts = UUID.randomUUID().toString()
        val endedBefore = UUID.randomUUID().toString()
        val disbursedLater = UUID.randomUUID().toString()
        fact(endedLater, "DISBURSED", "2026-05-02T10:00:00Z")
        fact(endedLater, "ENDED", "2026-09-01T00:00:00Z")
        fact(olderThanFacts, "ENDED", "2026-09-20T10:00:00Z")
        fact(endedBefore, "DISBURSED", "2026-05-02T10:00:00Z")
        fact(endedBefore, "ENDED", "2026-08-31T23:59:59Z")
        fact(disbursedLater, "DISBURSED", "2026-09-01T00:00:00Z")

        val missing: List<String> = capture(AUGUST).statusCode(201).body("status", equalTo("INCOMPLETE"))
            .extract().path("unresolved.instrumentId")

        assertThat(missing).containsExactlyInAnyOrder(endedLater, olderThanFacts)
    }

    @Test
    fun `when lending gives no book nothing is stored and the caller is not blamed`() {
        SourceStubs.lendingUp = false

        capture(AUGUST).statusCode(502)
        report(AUGUST).body("loanCoverage.status", equalTo("NOT_CAPTURED"))
    }

    @Test
    fun `a date that is not a past month end is refused`() {
        capture("2026-08-30").statusCode(400)
        capture("2999-12-31").statusCode(400)
        capture("august").statusCode(400)
    }

    private companion object {
        const val PATH = "/api/v1/anacredit"
        const val AUGUST = "2026-08-31"
        const val SEPTEMBER = "2026-09-30"
    }
}
