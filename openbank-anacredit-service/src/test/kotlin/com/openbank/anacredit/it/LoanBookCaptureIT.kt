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
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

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
        SourceStubs.beforeBook = {}
        SourceStubs.loans.clear()
        SourceStubs.loans += SourceStubs.loan(companyLoan, SourceStubs.COMPANY, "STAGE_3")
        SourceStubs.loans += SourceStubs.loan(personLoan, SourceStubs.PERSON, null)
    }

    private fun connection(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun sql(statement: String) {
        connection().use { c -> c.createStatement().use { it.execute(statement) } }
    }

    private fun fact(
        loan: String,
        kind: String,
        at: String,
        status: String = "ACTIVE",
        party: String = SourceStubs.COMPANY,
    ) = sql(
        """INSERT INTO loan_exposure_facts (event_id, source_reference, loan_id, effective_at, payload)
            VALUES ('${UUID.randomUUID()}', '${UUID.randomUUID()}', '$loan', '$at',
            '{"kind":"$kind","loanStatus":"$status","partyId":"$party","currency":"CZK"}')""",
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

        // Fully repaid: lending sends no ENDED for it, the last repayment carries the closed status.
        val repaidBefore = UUID.randomUUID().toString()
        fact(repaidBefore, "DISBURSED", "2026-05-02T10:00:00Z")
        fact(repaidBefore, "REPAID", "2026-07-02T10:00:00Z")
        fact(repaidBefore, "REPAID", "2026-08-02T10:00:00Z", "CLOSED")
        val repaidLater = UUID.randomUUID().toString()
        fact(repaidLater, "REPAID", "2026-09-02T10:00:00Z", "CLOSED")

        val missing: List<String> = capture(AUGUST).statusCode(201).body("status", equalTo("INCOMPLETE"))
            .extract().path("unresolved.instrumentId")

        assertThat(missing).containsExactlyInAnyOrder(endedLater, olderThanFacts, repaidLater)
    }

    @Test
    fun `a loan rescheduled since the date is unresolved`() {
        fact(companyLoan, "RESCHEDULED", "2026-08-31T23:59:59Z")
        fact(personLoan, "RESCHEDULED", "2026-09-04T10:00:00Z")
        capture(AUGUST).statusCode(201).body("status", equalTo("COMPLETE"))

        sql("DELETE FROM loan_exposure; DELETE FROM loan_exposure_capture")
        fact(companyLoan, "RESCHEDULED", "2026-09-04T10:00:00Z")
        capture(AUGUST).body("unresolved.missing", equalTo(listOf(listOf("RESCHEDULED"))))
    }

    @Test
    fun `a fact that arrives late withdraws the month's completeness`() {
        capture(AUGUST).body("status", equalTo("COMPLETE"))
        fact(UUID.randomUUID().toString(), "REPAID", "2026-09-01T00:30:00Z", "CLOSED", SourceStubs.PERSON)
        report(AUGUST).body("loanCoverage.status", equalTo("COMPLETE"))

        val missed = UUID.randomUUID().toString()
        fact(missed, "ENDED", "2026-09-01T00:30:00Z", "WRITTEN_OFF")

        report(AUGUST).body("loanCoverage.status", equalTo("INCOMPLETE"))
            .body("loanCoverage.unresolved.instrumentId", equalTo(listOf(missed)))
    }

    @Test
    fun `of two overlapping captures the complete one stays`() {
        val both = CyclicBarrier(2)
        val incomplete = SourceStubs.loan(companyLoan, SourceStubs.COMPANY, null)
        val firstIn = AtomicBoolean(true)
        val completeStored = CountDownLatch(1)
        // Both have passed the "already complete" check once both ask for the book. One then waits until the
        // other has stored a complete month, and gets a book that makes its own capture incomplete.
        SourceStubs.beforeBook = {
            both.await(20, TimeUnit.SECONDS)
            if (firstIn.getAndSet(false)) {
                completeStored.await(20, TimeUnit.SECONDS)
                SourceStubs.loans[0] = incomplete
            }
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val answers = (1..2).map {
                pool.submit<Int> {
                    given().post("$PATH/loan-captures/$AUGUST").statusCode().also { completeStored.countDown() }
                }
            }.map { it.get(60, TimeUnit.SECONDS) }

            assertThat(answers).containsExactlyInAnyOrder(201, 200)
            report(AUGUST).body("loanCoverage.status", equalTo("COMPLETE"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a capture waits while another transaction stores the same month`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            connection().use { other ->
                other.autoCommit = false
                other.createStatement().use {
                    it.execute("SELECT pg_advisory_xact_lock(hashtextextended('anacredit-loan-capture:$AUGUST', 0))")
                }
                val waiting = pool.submit<Int> { given().post("$PATH/loan-captures/$AUGUST").statusCode() }
                capture(SEPTEMBER).statusCode(201)
                assertThrows<TimeoutException> { waiting.get(3, TimeUnit.SECONDS) }

                other.rollback()
                assertThat(waiting.get(30, TimeUnit.SECONDS)).isEqualTo(201)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a book as large as lending may return is stored whole`() {
        SourceStubs.loans.clear()
        SourceStubs.loans += List(LARGEST_BOOK) {
            SourceStubs.loan(UUID.randomUUID().toString(), SourceStubs.COMPANY, "STAGE_1")
        }

        capture(AUGUST).statusCode(201).body("status", equalTo("COMPLETE"))
            .body("loanExposureCount", equalTo(LARGEST_BOOK))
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
        capture("2026-07-31").statusCode(400)
        capture("2999-12-31").statusCode(400)
        capture("august").statusCode(400)
    }

    private companion object {
        const val PATH = "/api/v1/anacredit"
        const val LARGEST_BOOK = 20_000
        const val AUGUST = "2026-08-31"
        const val SEPTEMBER = "2026-09-30"
    }
}
