// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.it

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Runs the real trigger: calling the method from a test would supply the context a scheduler may lack (#2148). */
@QuarkusTest
@TestProfile(LoanBookCaptureSchedulerIT.EverySecond::class)
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@QuarkusTestResource(SourceStubs::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "reporting-officer", roles = ["ROLE_OPERATOR"])
class LoanBookCaptureSchedulerIT {

    class EverySecond : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.anacredit.loan-book.cron" to "* * * * * ?",
        )
    }

    @Test
    fun `the schedule captures the month that ended`() {
        val lastMonthEnd = LocalDate.now(ZoneId.of("Europe/Prague")).withDayOfMonth(1).minusDays(1)
        SourceStubs.loans.clear()
        SourceStubs.loans += SourceStubs.loan(LOAN, SourceStubs.COMPANY, "STAGE_1")
        val deadline = Instant.now().plus(Duration.ofSeconds(30))
        var status: String
        do {
            Thread.sleep(500)
            status = given().get("/api/v1/anacredit/returns/$lastMonthEnd").then().statusCode(200)
                .extract().path("loanCoverage.status")
        } while (status == "NOT_CAPTURED" && Instant.now().isBefore(deadline))

        assertThat(status).isEqualTo("COMPLETE")
        given().get("/api/v1/anacredit/returns/$lastMonthEnd").then()
            .body("records.instrumentId", equalTo(listOf(LOAN)))
    }

    private companion object {
        const val LOAN = "33333333-3333-4333-8333-333333333333"
    }
}
