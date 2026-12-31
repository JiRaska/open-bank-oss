// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.usecase.LedgerBackfillVoidService
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** The allowance-movement read and the releases behind it, against a real Postgres (#9889). */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class AllowanceMovementIT {

    @Inject lateinit var dataSource: DataSource

    private val application = UUID.randomUUID()
    private val seeded = mutableListOf<UUID>()
    private val voidRequests = mutableListOf<UUID>()

    @AfterEach
    fun removeOwnRows() {
        // Shared test database: only this test's rows. The release rows go with their loan.
        for (loan in seeded) {
            for (table in listOf("loan_forbearance_measure", "loan_provisioning", "installment")) {
                sql("DELETE FROM $table WHERE loan_id = ?", loan)
            }
            sql("DELETE FROM lending_outbox WHERE aggregate_id = ?", loan)
            sql("DELETE FROM loan WHERE id = ?", loan)
        }
        voidRequests.forEach { sql("DELETE FROM ledger_backfill_void_request WHERE id = ?", it) }
        sql("DELETE FROM loan_application WHERE id = ?", application)
        sql("DELETE FROM provisioning_cycle_run WHERE period = ?", TO)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-finrep", roles = ["ROLE_API"])
    fun `every movement lands in its column and each stage ties from opening to closing`() {
        val before = read()
        openLoansMoving()
        loansLeaving()
        sql(
            "INSERT INTO provisioning_cycle_run (period, status, started_at, checked_at, missing_loans) " +
                "VALUES (?, 'COMPLETE', now(), now(), 0)",
            TO,
        )

        val report = read()

        assertThat(report["from"].asText()).isEqualTo("$FROM")
        assertThat(report["to"].asText()).isEqualTo("$TO")
        assertThat(report["cycleStatus"].asText()).isEqualTo("COMPLETE")
        val lines = report["lines"].filter { it["currency"].asText() == CURRENCY }.associateBy { it["stage"].asText() }
        assertThat(lines.keys).containsExactly("STAGE_1", "STAGE_2", "STAGE_3")
        // opening, origination, first assessment, credit risk, derecognition, write-off, closing
        assertLine(lines.getValue("STAGE_1"), "77", "3", "8", "-16", "-50", "0", "22")
        assertLine(lines.getValue("STAGE_2"), "109", "0", "30", "-100", "-9", "0", "30")
        assertLine(lines.getValue("STAGE_3"), "0", "0", "0", "650", "0", "-250", "400")
        val transfers = report["transfers"].filter { it["currency"].asText() == CURRENCY }
        assertThat(transfers).hasSize(1)
        assertThat(transfers[0]["fromStage"].asText()).isEqualTo("STAGE_1")
        assertThat(transfers[0]["toStage"].asText()).isEqualTo("STAGE_3")
        assertThat(transfers[0]["loans"].asLong()).isEqualTo(1)
        assertThat(transfers[0]["outstandingPrincipal"].decimalValue()).isEqualByComparingTo("900")

        fun added(count: String) = report[count].asLong() - before[count].asLong()
        assertThat(added("endedLoansWithoutRelease")).isEqualTo(1)
        assertThat(added("loansWithModelChange")).isEqualTo(1)
        assertThat(added("loansModified")).isEqualTo(1)
        assertThat(added("loansOnDemonstrationModel")).isEqualTo(1)
        assertThat(added("unassessedLoans")).isEqualTo(0)
    }

    private fun openLoansMoving() {
        // Stayed in stage 1: 10 -> 7. The rows inside the period do not count twice.
        loan("ACTIVE").also {
            provision(it, OPENING, "STAGE_1", "10.00")
            provision(it, FROM, "STAGE_1", "15.00")
            provision(it, TO, "STAGE_1", "7.00")
        }
        // Stage 1 -> 3 through 2: one transfer, from the opening stage to the closing one.
        val worse = loan("ACTIVE").also {
            provision(it, OPENING, "STAGE_1", "20.00")
            provision(it, FROM.plusDays(5), "STAGE_2", "60.00")
            provision(it, TO, "STAGE_3", "400.00", outstanding = "900.00", model = "calibrated-v2")
        }
        // Disbursed in the period: first assessment 3, then 5.
        loan("ACTIVE", disbursed = "2096-02-10T09:00:00Z").also {
            provision(it, LocalDate.of(2096, 2, 10), "STAGE_1", "3.00")
            provision(it, TO, "STAGE_1", "5.00")
        }
        // Disbursed before the period, first assessed in it: not an origination.
        loan("ACTIVE").also { provision(it, TO, "STAGE_2", "30.00", model = "noop-flat-v1") }
        sql(
            "INSERT INTO loan_forbearance_measure (loan_id, loan_version, granted_on, granted_by, recorded_at) " +
                "VALUES (?, 1, ?, 'officer', now())",
            worse,
            TO,
        )
    }

    private fun loansLeaving() {
        // Repaid in the period and written off on its last day.
        loan("CLOSED").also { release(it, provision(it, OPENING, "STAGE_1", "4.00"), "4.00", FROM) }
        loan("WRITTEN_OFF").also {
            provision(it, OPENING, "STAGE_2", "100.00")
            release(it, provision(it, TO.minusDays(1), "STAGE_3", "250.00"), "250.00", TO)
        }
        // Released before the period, and after it: absent, and still in the closing balance.
        loan("SETTLED").also { release(it, provision(it, OPENING, "STAGE_1", "1000.00"), "1000.00", OPENING) }
        loan("SETTLED").also { release(it, provision(it, TO, "STAGE_1", "8.00"), "8.00", TO.plusDays(1)) }
        // Ended with an allowance and no recorded release.
        loan("CLOSED").also { provision(it, OPENING, "STAGE_1", "2.00") }
        // Voided ledger backfill: offset in the ledger on the void date, no release was queued.
        voided(loan("UNWOUND").also { provision(it, OPENING, "STAGE_1", "40.00") }, FROM.plusDays(1))
        // Assessed on the first day of the period, released with the date of the day before.
        loan("CLOSED").also {
            provision(it, OPENING, "STAGE_1", "1.00")
            release(it, provision(it, FROM, "STAGE_1", "6.00"), "6.00", OPENING)
        }
        // Released twice under one reference: the ledger books it once.
        loan("CLOSED").also {
            val assessment = provision(it, OPENING, "STAGE_2", "9.00")
            repeat(2) { _ -> release(it, assessment, "9.00", FROM) }
        }
    }

    @Test
    @TestSecurity(user = "service-account-openbank-finrep", roles = ["ROLE_API"])
    fun `a missing, malformed or reversed period is a 400`() {
        given().queryParam("from", "$FROM").get(PATH).then().statusCode(400)
        given().queryParam("to", "$TO").get(PATH).then().statusCode(400)
        given().queryParam("from", "1.1.2096").queryParam("to", "$TO").get(PATH).then().statusCode(400)
        given().queryParam("from", "$TO").queryParam("to", "$FROM").get(PATH).then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "teller", roles = ["ROLE_LENDING_OFFICER"])
    fun `a role outside the reporting readers is refused`() {
        given().queryParam("from", "$FROM").queryParam("to", "$TO").get(PATH).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "credit-risk", roles = ["ROLE_CREDIT_RISK"])
    fun `writing a loan off over HTTP records the release with the posting`() {
        val today = LocalDate.now(ZoneId.of("Europe/Prague"))
        val loan = loan("ACTIVE", currency = "CZK")
        val assessment = provision(loan, today, "STAGE_3", "123.45", currency = "CZK")
        sql(
            "INSERT INTO installment (loan_id, number, due_date, currency, opening_balance, principal, interest, " +
                "payment, closing_balance) VALUES (?, 1, '2098-07-01', 'CZK', 1000, 1000, 0, 1000, 0)",
            loan,
        )

        given().contentType("application/json").body("""{"writtenOffBy":"credit-risk"}""")
            .post("/api/v1/lending/loans/$loan/writeoff").then().statusCode(200)

        assertThat(releases("loan_allowance_release", loan)).containsExactly("$assessment 123.45 CZK $today")
    }

    @Test
    fun `V46 recovers releases queued before the table existed and records later ones`() {
        val schema = "v46_backfill_${UUID.randomUUID().toString().replace("-", "")}"
        try {
            flyway(schema, "45").migrate()
            val earlier = loan("CLOSED", schema = schema)
            val assessedEarlier = provision(earlier, OPENING, "STAGE_1", "12.50", schema = schema)
            release(earlier, assessedEarlier, "12.50", FROM, schema)
            val open = loan("ACTIVE", schema = schema)
            provision(open, OPENING, "STAGE_1", "6.00", schema = schema)
            posting(open, "loan:$open:provisioning:$OPENING", "6.00", OPENING, schema)
            // Voided before V43 marked voids: only the evidence event says so. 23:30 UTC is the next day here.
            val voided = loan("UNWOUND", schema = schema)
            val assessedVoided = provision(voided, OPENING, "STAGE_1", "40.00", schema = schema)
            sql(
                "INSERT INTO $schema.lending_outbox (event_id, aggregate_id, event_type, payload, status, " +
                    "created_at) VALUES (?, ?, 'credit.loan.transition', ?, 'SENT', now())",
                UUID.randomUUID(),
                voided,
                """{"reason":"${LedgerBackfillVoidService.VOID_REASON}","occurredAt":"2096-01-04T23:30:00Z"}""",
            )

            flyway(schema, "46").migrate()

            val table = "$schema.loan_allowance_release"
            assertThat(releases(table, earlier)).containsExactly("$assessedEarlier 12.50 $CURRENCY $FROM")
            assertThat(releases(table, voided)).containsExactly("$assessedVoided 40.00 $CURRENCY 2096-01-05")
            assertThat(releases(table, open)).describedAs("a charge is not a release").isEmpty()
        } finally {
            sql("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    @Test
    fun `V46 lets a transaction that wrote the outbox first finish, and recovers its release`() {
        val schema = "v46_lock_${UUID.randomUUID().toString().replace("-", "")}"
        try {
            flyway(schema, "45").migrate()
            val loan = loan("ACTIVE", schema = schema)
            val assessment = provision(loan, OPENING, "STAGE_3", "70.00", schema = schema)
            val migration = dataSource.connection.use { writeOff ->
                writeOff.autoCommit = false
                release(loan, assessment, "70.00", FROM, schema, writeOff)
                val running = CompletableFuture.runAsync { flyway(schema, "46").migrate() }
                awaitLockWait(schema)
                // Longer than the server's deadlock check: a migration that keeps its locks is caught here.
                Thread.sleep(DEADLOCK_CHECK_MS)
                sql("UPDATE $schema.loan SET status = 'WRITTEN_OFF' WHERE id = ?", loan, on = writeOff)
                writeOff.commit()
                running
            }
            migration.get(1, TimeUnit.MINUTES)

            assertThat(releases("$schema.loan_allowance_release", loan))
                .containsExactly("$assessment 70.00 $CURRENCY $FROM")
        } finally {
            sql("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    /** Until the migration waits for the outbox of [schema], which the open transaction has written. */
    private fun awaitLockWait(schema: String) {
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)
        while (!waitsForOutbox(schema)) {
            check(System.nanoTime() < deadline) { "The migration never waited for the outbox" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun waitsForOutbox(schema: String): Boolean = dataSource.connection.use { c ->
        c.prepareStatement(
            "SELECT 1 FROM pg_locks WHERE NOT granted AND relation = to_regclass('$schema.lending_outbox')",
        ).use { s -> s.executeQuery().use { it.next() } }
    }

    private fun assertLine(line: JsonNode, vararg expected: String) {
        val columns = listOf(
            "opening",
            "origination",
            "firstAssessment",
            "creditRiskChange",
            "derecognition",
            "writeOff",
            "closing",
        )
        val amounts = columns.map { line[it].decimalValue().stripTrailingZeros().toPlainString() }
        assertThat(amounts).describedAs(line["stage"].asText()).containsExactly(*expected)
        val moved = columns.drop(1).dropLast(1).fold(BigDecimal.ZERO) { sum, c -> sum + line[c].decimalValue() }
        assertThat(line["opening"].decimalValue() + moved).isEqualByComparingTo(line["closing"].decimalValue())
    }

    private fun flyway(schema: String, target: String) = Flyway.configure()
        .dataSource(dataSource)
        .schemas(schema)
        .defaultSchema(schema)
        .locations("classpath:db/migration")
        .target(target)
        .load()

    private fun read(): JsonNode = ObjectMapper().readTree(
        given().queryParam("from", "$FROM").queryParam("to", "$TO").get(PATH).then().statusCode(200)
            .extract().asString(),
    )

    private fun loan(
        status: String,
        disbursed: String = "2095-06-01T09:00:00Z",
        currency: String = CURRENCY,
        schema: String = "public",
    ): UUID {
        val id = UUID.randomUUID()
        sql(
            "INSERT INTO $schema.loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) " +
                "VALUES (?, ?, 100, 'CZK', 0.05, 12, '2098-07-01', 'DISBURSED', 'allowance-movement-it') " +
                "ON CONFLICT (id) DO NOTHING",
            application,
            UUID.randomUUID(),
        )
        sql(
            "INSERT INTO $schema.loan (id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status, disbursed_at) VALUES (?, ?, ?, 1000, '$currency', " +
                "0.05, 12, 'ANNUITY', '2098-07-01', '$status'::$schema.loan_status, ?)",
            id,
            application,
            UUID.randomUUID(),
            OffsetDateTime.parse(disbursed),
        )
        if (schema == "public") seeded += id
        return id
    }

    @Suppress("LongParameterList")
    private fun provision(
        loan: UUID,
        asOf: LocalDate,
        stage: String,
        ecl: String,
        outstanding: String = "1000.00",
        model: String = "calibrated-v1",
        currency: String = CURRENCY,
        schema: String = "public",
    ): UUID {
        val id = UUID.randomUUID()
        sql(
            "INSERT INTO $schema.loan_provisioning (id, loan_id, period, as_of, outstanding_balance, currency, " +
                "days_past_due, bucket, stage, expected_credit_loss, model_version, created_at) VALUES (?, ?, ?, ?, " +
                "?::numeric, '$currency', 0, 'CURRENT', '$stage', ?::numeric, '$model', ?)",
            id,
            loan,
            "$asOf",
            asOf,
            outstanding,
            ecl,
            OffsetDateTime.parse("${asOf}T05:00:00Z"),
        )
        return id
    }

    /** The command the service queues when a loan leaves the book; the trigger does the rest. */
    @Suppress("LongParameterList")
    private fun release(
        loan: UUID,
        assessment: UUID,
        amount: String,
        on: LocalDate,
        schema: String = "public",
        tx: Connection? = null,
    ) = posting(loan, "loan:$loan:allowance-release:$assessment", "-$amount", on, schema, tx)

    @Suppress("LongParameterList")
    private fun posting(
        loan: UUID,
        reference: String,
        amount: String,
        on: LocalDate,
        schema: String,
        tx: Connection? = null,
    ) = sql(
        "INSERT INTO $schema.lending_outbox (event_id, aggregate_id, event_type, payload, status, created_at, " +
            "sent_at) VALUES (?, ?, 'lending.allowance.posting', ?, 'SENT', now(), now())",
        UUID.randomUUID(),
        loan,
        """{"reference":"$reference","loanId":"$loan","amount":$amount,"currency":"$CURRENCY",""" +
            """"accountingDate":"$on","eventPayload":null}""",
        on = tx,
    )

    private fun voided(loan: UUID, on: LocalDate) {
        val request = UUID.randomUUID().also { voidRequests += it }
        sql(
            "INSERT INTO ledger_backfill_void_request (id, source_request_id, state, void_date, plan_hash, " +
                "loan_count, leg_count, proposed_by, proposed_at) " +
                "VALUES (?, ?, 'EXECUTED', ?, 'allowance-movement-it', 1, 1, 'maker', now())",
            request,
            UUID.randomUUID(),
            on,
        )
        sql("INSERT INTO loan_ledger_void (loan_id, void_request_id, started_at) VALUES (?, ?, now())", loan, request)
    }

    private fun releases(table: String, loan: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement(
            "SELECT provisioning_id, amount, currency, released_on FROM $table WHERE loan_id = ?",
        ).use { s ->
            s.setObject(1, loan)
            s.executeQuery().use { rs ->
                generateSequence {
                    if (rs.next()) (1..COLUMNS).joinToString(" ") { rs.getString(it) } else null
                }.toList()
            }
        }
    }

    /** Commits at once, unless it is part of the open transaction [on]. */
    private fun sql(query: String, vararg parameters: Any, on: Connection? = null) {
        if (on == null) {
            dataSource.connection.use { c ->
                c.autoCommit = true
                execute(c, query, parameters)
            }
        } else {
            execute(on, query, parameters)
        }
    }

    private fun execute(c: Connection, query: String, parameters: Array<out Any>) {
        c.prepareStatement(query).use { s ->
            parameters.forEachIndexed { i, v -> s.setObject(i + 1, v) }
            s.executeUpdate()
        }
    }

    private companion object {
        /** No other test books loans in this currency, so the lines hold this test's loans only. */
        const val CURRENCY = "NOK"
        const val COLUMNS = 4
        const val POLL_MS = 20L
        const val DEADLOCK_CHECK_MS = 1_500L
        val FROM: LocalDate = LocalDate.of(2096, 1, 1)
        val TO: LocalDate = LocalDate.of(2096, 3, 31)
        val OPENING: LocalDate = FROM.minusDays(1)
        const val PATH = "/api/v1/lending/reporting/allowance-movements"
    }
}
