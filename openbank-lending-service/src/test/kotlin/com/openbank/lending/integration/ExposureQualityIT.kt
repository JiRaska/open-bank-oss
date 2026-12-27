// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.ForbearanceMeasureRepository
import com.openbank.lending.domain.model.ForbearanceMeasure
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/** The exposure-quality read and the measures behind it, against a real Postgres (#9888). */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class ExposureQualityIT {

    @Inject lateinit var measures: ForbearanceMeasureRepository

    @Inject lateinit var dataSource: DataSource

    private val application = UUID.randomUUID()
    private val seeded = mutableListOf<UUID>()

    @AfterEach
    fun removeOwnRows() {
        // Shared test database: only this test's rows.
        for (loan in seeded) {
            for (table in listOf("loan_forbearance_measure", "loan_provisioning", "collateral", "installment")) {
                sql("DELETE FROM $table WHERE loan_id = ?", loan)
            }
            sql("DELETE FROM lending_outbox WHERE aggregate_id = ?", loan)
            sql("DELETE FROM loan WHERE id = ?", loan)
        }
        sql("DELETE FROM loan_application WHERE id = ?", application)
        sql("DELETE FROM provisioning_cycle_run WHERE period = ?", AS_OF)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-finrep", roles = ["ROLE_API"])
    fun `classification comes from the day's record and only measures granted by then count`() {
        val npl = loan("CZK", "ACTIVE").also { provision(it, AS_OF, "1000.00", 120, "STAGE_3", "400.00") }
        val modified = loan("CZK", "ACTIVE").also { provision(it, AS_OF, "500.00", 0, "STAGE_1", "5.00") }
        val later = loan("CZK", "ACTIVE").also { provision(it, AS_OF, "300.00", 0, "STAGE_1", "3.00") }
        // Settled since, but on the book and assessed on the report date.
        loan("CZK", "SETTLED").also { provision(it, AS_OF, "200.00", 0, "STAGE_1", "2.00") }
        val unrecorded = loan("CZK", "ACTIVE").also { provision(it, AS_OF, "0.00", 0, "STAGE_1", "0.00") }
        // Never assessed on the report date: counted, not classified.
        loan("CZK", "ACTIVE").also { provision(it, AS_OF.minusDays(1), "77.00", 0, "STAGE_1", "1.00") }
        grant(npl, AS_OF.minusDays(10), wasNonPerforming = true)
        grant(modified, AS_OF, wasNonPerforming = null)
        grant(later, AS_OF.plusDays(1), wasNonPerforming = false)
        // 400 fair value + a guarantee: the two together stop at the carrying amount, 600.
        security(npl, "VEHICLE", "400.00")
        security(npl, "GUARANTEE", "900.00")
        security(modified, "REAL_ESTATE", "9000.00", status = "PENDING")
        // Approved, but in euro: counted, never added to a crown amount.
        security(modified, "GUARANTEE", "50.00", currency = "EUR")
        // Stage 3 between the measure and the report date, performing again on it.
        provision(modified, AS_OF.minusDays(3), "500.00", 95, "STAGE_3", "50.00")
        grant(modified, AS_OF.minusDays(4), wasNonPerforming = false, version = 2)
        // Announced by an instance that did not record the measure.
        sql(
            "INSERT INTO lending_outbox (event_id, aggregate_id, event_type, payload, status, created_at) " +
                "VALUES (?, ?, 'loan.rescheduled', '{}', 'SENT', TIMESTAMPTZ '2097-12-30 10:00+00')",
            UUID.randomUUID(),
            unrecorded,
        )
        // A measure recorded after the report date does not hide it.
        grant(unrecorded, AS_OF.plusDays(2), wasNonPerforming = false)
        sql(
            "INSERT INTO provisioning_cycle_run (period, status, started_at, checked_at, missing_loans) " +
                "VALUES (?, 'INCOMPLETE', now(), now(), 1)",
            AS_OF,
        )

        val report = read()

        assertThat(report["asOf"].asText()).isEqualTo(AS_OF.toString())
        assertThat(report["cycleStatus"].asText()).isEqualTo("INCOMPLETE")
        assertThat(report["unassessedLoans"].asLong()).isGreaterThanOrEqualTo(1)
        assertThat(report["loansWithForeignCurrencySecurity"].asLong()).isEqualTo(1)
        assertThat(report["reschedulesWithoutMeasure"].asLong()).isEqualTo(1)
        val lines = report["lines"].filter { it["currency"].asText() == "CZK" }
        assertThat(lines).hasSize(3)
        val bad = lines.single { it["stage"].asText() == "STAGE_3" }
        assertThat(bad["daysPastDue"].asInt()).isEqualTo(120)
        assertThat(bad["forborne"].asBoolean()).isTrue()
        assertThat(bad["nonPerformingBeforeForbearance"].asBoolean()).isTrue()
        assertThat(bad["outstandingPrincipal"].decimalValue()).isEqualByComparingTo("1000")
        assertThat(bad["collateralReceived"].decimalValue()).isEqualByComparingTo("400")
        assertThat(bad["guaranteesReceived"].decimalValue()).isEqualByComparingTo("200")
        val forborne = lines.single { it["stage"].asText() == "STAGE_1" && it["forborne"].asBoolean() }
        assertThat(forborne["nonPerformingBeforeForbearance"].isNull).isTrue()
        assertThat(forborne["nonPerformingSinceForbearance"].asBoolean()).isTrue()
        assertThat(forborne["guaranteesReceived"].decimalValue()).isEqualByComparingTo("0")
        assertThat(forborne["collateralReceived"].decimalValue()).isEqualByComparingTo("0")
        val clean = lines.single { !it["forborne"].asBoolean() }
        assertThat(clean["loans"].asLong()).isEqualTo(3)
        assertThat(clean["nonPerformingSinceForbearance"].asBoolean()).isFalse()
        assertThat(clean["outstandingPrincipal"].decimalValue()).isEqualByComparingTo("500")
        assertThat(clean["demonstrationModel"].asBoolean()).isFalse()
    }

    @Test
    @TestSecurity(user = "service-account-openbank-finrep", roles = ["ROLE_API"])
    fun `a date without a provisioning run says so and a missing date is a 400`() {
        val report = read()
        assertThat(report["cycleStatus"].isNull).isTrue()
        assertThat(report["lines"]).isEmpty()

        given().get(PATH).then().statusCode(400)
        given().queryParam("asOf", "31.12.2097").get(PATH).then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "teller", roles = ["ROLE_LENDING_OFFICER"])
    fun `a role outside the reporting readers is refused`() {
        given().queryParam("asOf", AS_OF.toString()).get(PATH).then().statusCode(403)
    }

    @Test
    fun `a retried reschedule keeps one measure with the facts of the retry`() {
        val loan = loan("CZK", "ACTIVE")
        grant(loan, AS_OF, wasNonPerforming = true)
        grant(loan, AS_OF.plusDays(3), wasNonPerforming = false)

        assertThat(measureRows("loan_forbearance_measure", loan)).containsExactly("${AS_OF.plusDays(3)} false")
    }

    @Test
    @TestSecurity(user = "credit-risk", roles = ["ROLE_CREDIT_RISK"])
    fun `rescheduling an assessed loan over HTTP succeeds and records the measure`() {
        for ((stage, expected) in listOf("STAGE_3" to true, "STAGE_1" to false)) {
            val loan = loan("CZK", "ACTIVE")
            provision(loan, AS_OF, "1000.00", 0, stage, "1.00")
            sql(
                "INSERT INTO installment (loan_id, number, due_date, currency, opening_balance, principal, interest, " +
                    "payment, closing_balance) VALUES (?, 1, '2098-07-01', 'CZK', 1000, 1000, 0, 1000, 0)",
                loan,
            )

            given().contentType("application/json").body(
                """{"newNominalAnnualRate":0.04,"newTermPeriods":6,"newFirstDueDate":"2098-08-01",
                    "principalForgiveness":{"amount":"0.00","currency":{"code":"CZK"}}}""",
            ).post("/api/v1/lending/loans/$loan/reschedule").then().statusCode(200)

            val today = LocalDate.now(ZoneId.of("Europe/Prague"))
            assertThat(measureRows("loan_forbearance_measure", loan)).containsExactly("$today $expected")
        }
    }

    @Test
    fun `V42 recovers measures granted before the table existed from the service's own events`() {
        val schema = "v42_backfill_${UUID.randomUUID().toString().replace("-", "")}"
        try {
            // The last version below V42 on this branch; versions merged in between are applied with V42.
            flyway(schema, "38").migrate()
            val assessedBefore = loan("CZK", "ACTIVE", schema)
            val neverAssessed = loan("CZK", "ACTIVE", schema)
            val ownTime = loan("CZK", "ACTIVE", schema)
            provision(assessedBefore, AS_OF.minusDays(5), "10.00", 95, "STAGE_3", "1.00", schema)
            val events = mapOf(
                assessedBefore to "{}",
                neverAssessed to "{}",
                ownTime to """{"occurredAt":"2097-03-05T10:00:00Z"}""",
            )
            for ((loan, payload) in events) {
                sql(
                    "INSERT INTO $schema.lending_outbox (event_id, aggregate_id, event_type, payload, status, " +
                        "created_at) VALUES (?, ?, 'loan.rescheduled', ?, 'SENT', TIMESTAMPTZ '2097-12-30 23:30+00')",
                    UUID.randomUUID(),
                    loan,
                    payload,
                )
            }

            flyway(schema, "42").migrate()

            // 23:30 UTC is already the next accounting day in Prague.
            assertThat(measureRows("$schema.loan_forbearance_measure", assessedBefore))
                .containsExactly("2097-12-31 true")
            assertThat(measureRows("$schema.loan_forbearance_measure", neverAssessed))
                .containsExactly("2097-12-31 null")
            assertThat(measureRows("$schema.loan_forbearance_measure", ownTime))
                .describedAs("the event's own time wins over the outbox row's")
                .containsExactly("2097-03-05 null")
        } finally {
            sql("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    private fun flyway(schema: String, target: String) = Flyway.configure()
        .dataSource(dataSource)
        .schemas(schema)
        .defaultSchema(schema)
        .locations("classpath:db/migration")
        .target(target)
        .load()

    private fun read(): JsonNode = ObjectMapper().readTree(
        given().queryParam("asOf", AS_OF.toString()).get(PATH).then().statusCode(200).extract().asString(),
    )

    /** The enum types belong to the schema the migrations ran in, so a copy from `public` would not cast. */
    private fun loan(currency: String, status: String, schema: String = "public"): UUID {
        val id = UUID.randomUUID()
        sql(
            "INSERT INTO $schema.loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) " +
                "VALUES (?, ?, 100, 'CZK', 0.05, 12, '2098-07-01', 'DISBURSED', 'exposure-quality-it') " +
                "ON CONFLICT (id) DO NOTHING",
            application,
            UUID.randomUUID(),
        )
        sql(
            "INSERT INTO $schema.loan (id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status, disbursed_at) " +
                "VALUES (?, ?, ?, 1000, ?, 0.05, 12, 'ANNUITY', '2098-07-01', ?::$schema.loan_status, " +
                "'2097-01-01 09:00+00')",
            id,
            application,
            UUID.randomUUID(),
            currency,
            status,
        )
        if (schema == "public") seeded += id
        return id
    }

    @Suppress("LongParameterList")
    private fun provision(
        loan: UUID,
        asOf: LocalDate,
        outstanding: String,
        dpd: Int,
        stage: String,
        ecl: String,
        schema: String = "public",
    ) = sql(
        "INSERT INTO $schema.loan_provisioning (loan_id, period, as_of, outstanding_balance, currency, " +
            "days_past_due, bucket, stage, expected_credit_loss, model_version, created_at) " +
            "VALUES (?, ?, ?, ?::numeric, 'CZK', ?, " +
            "'CURRENT', '$stage', ?::numeric, 'calibrated-v1', ?)",
        loan,
        asOf.toString(),
        asOf,
        outstanding,
        dpd,
        ecl,
        OffsetDateTime.parse("${asOf}T05:00:00Z"),
    )

    private fun security(
        loan: UUID,
        type: String,
        value: String,
        status: String = "APPROVED",
        currency: String = "CZK",
    ) = sql(
        "INSERT INTO collateral (loan_id, type, market_value, currency, haircut, status, registered_by, decided_by, " +
            "decided_at) VALUES (?, '$type', ?::numeric, '$currency', 0, '$status', 'maker', 'checker', " +
            "'2097-06-01 09:00+00')",
        loan,
        value,
    )

    private fun grant(loan: UUID, on: LocalDate, wasNonPerforming: Boolean?, version: Long = 1) {
        VertxContextSupport.subscribeAndAwait {
            measures.record(
                ForbearanceMeasure(LoanId(loan), version, on, wasNonPerforming, "officer", OffsetDateTime.now()),
            )
        }
    }

    private fun measureRows(table: String, loan: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement("SELECT granted_on, was_non_performing FROM $table WHERE loan_id = ?").use { s ->
            s.setObject(1, loan)
            s.executeQuery().use { rs ->
                generateSequence { if (rs.next()) "${rs.getDate(1)} ${rs.getObject(2)}" else null }.toList()
            }
        }
    }

    private fun sql(query: String, vararg parameters: Any) {
        dataSource.connection.use { c ->
            c.autoCommit = true
            c.prepareStatement(query).use { s ->
                parameters.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeUpdate()
            }
        }
    }

    private companion object {
        /** Far from every other test's dates, so the aggregate holds this test's loans only. */
        val AS_OF: LocalDate = LocalDate.of(2097, 12, 31)
        const val PATH = "/api/v1/lending/reporting/exposure-quality"
    }
}
