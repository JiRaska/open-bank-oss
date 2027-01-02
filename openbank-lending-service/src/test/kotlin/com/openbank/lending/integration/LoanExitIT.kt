// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.application.usecase.LoanExitIncompleteException
import com.openbank.lending.application.usecase.TerminationService
import com.openbank.lending.infrastructure.adapter.LedgerAnswers
import com.openbank.lending.it.TestRecordingLedgerPostingPort
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.response.Response
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.asUni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.inject.Inject
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.QueryParam
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.SoftAssertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource

/**
 * Settlement and withdrawal with failures between their steps (#20399), over real HTTP and Postgres.
 * The fixture has an overdue installment. A background accrual between the eligibility check and the
 * withdrawal would book its interest first, skipping the interest posting that must fail on this attempt.
 */
@QuarkusTest
@TestProfile(LedgerBackfillIT.NoServicingSchedulersProfile::class)
@TestSecurity(user = "exit-it", roles = ["ROLE_CREDIT_RISK"])
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class LoanExitIT {
    @Inject lateinit var db: DataSource

    @Inject lateinit var ledger: TestRecordingLedgerPostingPort

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var packs: CompliancePackRegistry

    /** Two installments of 100.00 principal and 10.00 interest, the first one due yesterday. */
    private class Fixture(val loan: UUID, val rows: List<UUID>)

    @BeforeEach
    fun activatePack() = ExitTestPack.activate(packs)

    // --- settlement --------------------------------------------------------------------------------

    @Test
    fun `a settlement that failed after its postings books exactly what was owed, whatever is tried in between`() {
        val f = quoted()

        failingLoanUpdate(f) { step(f, "settle") }
        assertThat(principalBooked(f)).describedAs("both entries were posted before the failure")
            .isEqualByComparingTo("200.00")
        val repayments = listOf(repay(f, "40.00"), repayInstallment(f))
        val retried = step(f, "settle")

        assertThat(retried.statusCode).describedAs(retried.asString()).isEqualTo(200)
        assertThat(status(f)).isEqualTo("CLOSED")
        // Every credit to the receivable, from repayments and the settlement together: 200.00 were owed.
        assertThat(principalBooked(f)).isEqualByComparingTo("200.00")
        assertThat(booked(f, PostingKind.EARLY_REPAYMENT_COMPENSATION)).isEqualByComparingTo("2.00")
        assertThat(repayments.map { it.statusCode }).containsExactly(409, 409)
        assertThat(repayments.first().jsonPath().getString("error")).isEqualTo("SETTLEMENT_IN_PROGRESS")
        assertThat(repayments.last().asString()).contains("settlement").contains("not complete")
        assertThat(count("SELECT count(*) FROM loan_repayment WHERE loan_id = ?", f.loan)).isZero()
    }

    @Test
    fun `an open settlement refuses what would change the loan, survives its quote and is finished once`() {
        val f = quoted()
        ledger.failOnce += "settle-${quoteOf(f)}-compensation"

        val failed = step(f, "settle")

        assertThat(failed.statusCode).describedAs(failed.asString()).isEqualTo(503)
        assertThat(failed.jsonPath().getString("error")).isEqualTo("SETTLEMENT_INCOMPLETE")
        assertThat(failed.asString()).doesNotContain("injected")
        listOf("settlement-quote", "withdrawal", "mark-delinquent").forEach { path ->
            val refused = step(f, path)
            assertThat(refused.statusCode).describedAs("$path ${refused.asString()}").isEqualTo(409)
            assertThat(refused.jsonPath().getString("error")).isEqualTo("SETTLEMENT_IN_PROGRESS")
        }
        assertThat(step(f, "writeoff", """{"writtenOffBy":"risk"}""").statusCode).isEqualTo(409)
        assertThat(booked(f, PostingKind.WRITE_OFF)).isZero()
        sql("UPDATE settlement_quote SET valid_until = ? WHERE loan_id = ?", LocalDate.now().minusDays(1), f.loan)

        assertThat(step(f, "settle").statusCode).isEqualTo(200)

        assertThat(principalBooked(f)).isEqualByComparingTo("200.00")
        assertThat(booked(f, PostingKind.EARLY_REPAYMENT_COMPENSATION)).isEqualByComparingTo("2.00")
        assertThat(count("SELECT count(*) FROM settlement_quote WHERE loan_id = ? AND settled_at IS NOT NULL", f.loan))
            .isEqualTo(1)
        assertThat(step(f, "settle").statusCode).isEqualTo(422)
        assertThat(transitions(f, "CLOSED")).isEqualTo(1)
    }

    @Test
    fun `a settlement finishes a begun accrual before it closes the loan`() {
        val f = fixture()
        unfinishedAccrual(f)
        assertThat(step(f, "settlement-quote").statusCode).isEqualTo(201)

        val settled = step(f, "settle")

        assertThat(settled.statusCode).describedAs(settled.asString()).isEqualTo(200)
        assertThat(status(f)).isEqualTo("CLOSED")
        assertThat(booked(f, PostingKind.INTEREST_ACCRUAL)).isEqualByComparingTo("10.00")
        val open = "SELECT count(*) FROM lending_accrual_progress WHERE loan_id = ? AND completed_at IS NULL"
        assertThat(count(open, f.loan)).isZero()
        assertThat(count("SELECT count(*) FROM installment WHERE loan_id = ? AND interest_accrued", f.loan))
            .isEqualTo(1)
    }

    @Test
    fun `a settlement stays open while the ledger refuses a begun accrual and a retry finishes both`() {
        val f = fixture()
        val accrual = unfinishedAccrual(f)
        assertThat(step(f, "settlement-quote").statusCode).isEqualTo(201)
        ledger.failOnce += accrual.reference

        val refused = step(f, "settle")

        assertThat(refused.statusCode).describedAs(refused.asString()).isEqualTo(503)
        assertThat(refused.jsonPath().getString("error")).isEqualTo("SETTLEMENT_INCOMPLETE")
        assertThat(status(f)).isEqualTo("SETTLEMENT_QUOTED")
        assertThat(booked(f, PostingKind.SETTLEMENT)).isZero()
        assertThat(step(f, "settle").statusCode).isEqualTo(200)
        assertThat(status(f)).isEqualTo("CLOSED")
        assertThat(booked(f, PostingKind.INTEREST_ACCRUAL)).isEqualByComparingTo("10.00")
        val open = "SELECT count(*) FROM lending_accrual_progress WHERE loan_id = ? AND completed_at IS NULL"
        assertThat(count(open, f.loan)).isZero()
    }

    @Test
    fun `two settle requests at once close the loan once`() {
        repeat(CONCURRENT_ROUNDS) {
            val f = quoted()

            val answers = List(2) { CompletableFuture.supplyAsync { step(f, "settle") } }.map { it.join() }

            // The later one either joined the open settlement or found the loan closed.
            assertThat(answers.map { it.statusCode }).contains(200).allMatch { it == 200 || it == 422 }
            assertThat(transitions(f, "CLOSED")).isEqualTo(1)
            assertThat(principalBooked(f)).isEqualByComparingTo("200.00")
        }
    }

    @Test
    fun `a repayment and a settlement at once never book more than was owed`() {
        repeat(CONCURRENT_ROUNDS) {
            val f = quoted()

            val repaid = CompletableFuture.supplyAsync { repay(f, "40.00") }
            val settled = CompletableFuture.supplyAsync { step(f, "settle") }

            assertThat(repaid.join().statusCode).isIn(201, 409)
            // 422: the repayment came first and was not finished yet.
            if (settled.join().statusCode != 200) assertThat(step(f, "settle").statusCode).isEqualTo(200)
            assertThat(principalBooked(f)).isEqualByComparingTo("200.00")
        }
    }

    @Test
    fun `an exit is posted as real or synthetic as it was decided, whoever retries it`() {
        listOf(false, true).forEach { decidedAs ->
            val f = quoted()
            val quote = quoteOf(f)
            ledger.failOnce += "settle-$quote-compensation"

            settleAs(f, synthetic = decidedAs)
            assertThat(status(f)).isEqualTo("SETTLEMENT_QUOTED")
            settleAs(f, synthetic = !decidedAs)

            assertThat(status(f)).isEqualTo("CLOSED")
            assertThat(ledger.taints["settle-$quote-principal"]).containsExactly(decidedAs, decidedAs)
            assertThat(ledger.taints["settle-$quote-compensation"]).containsExactly(decidedAs, decidedAs)
        }
    }

    @Test
    fun `the service's own mapper reads the amount the ledger sends as a number`() {
        val posting = LedgerPosting("it-ref", UUID.randomUUID(), Money.of("1.00", "EUR"), PostingKind.SETTLEMENT)

        val receipt = LedgerAnswers.adapter(LedgerAnswers.READABLE, Clock.systemUTC(), mapper)
            .postForReceipt(posting).await().indefinitely()

        assertThat(receipt.booked).isEqualTo(Money.of("11900.00", "EUR"))
    }

    // --- withdrawal --------------------------------------------------------------------------------

    @Test
    fun `a withdrawal is finished with the interest it was accepted with and nothing accrues meanwhile`() {
        val f = fixture()
        assertThat(accruable()).contains(f.loan.toString())
        ledger.failOnce += "withdraw-interest-${f.loan}"

        assertThat(step(f, "withdrawal").jsonPath().getString("error")).isEqualTo("WITHDRAWAL_INCOMPLETE")

        val interest = one("SELECT charge_amount::text FROM loan_exit WHERE loan_id = ?", f.loan)
        assertThat(BigDecimal(interest)).isPositive()
        assertThat(repay(f, "40.00").jsonPath().getString("error")).isEqualTo("WITHDRAWAL_IN_PROGRESS")
        val reschedule = """{"newTermPeriods":3,"newNominalAnnualRate":0.05,"newFirstDueDate":"2099-01-01",""" +
            """"principalForgiveness":{"amount":"0.00","currency":{"code":"EUR"}}}"""
        val rescheduled = step(f, "reschedule", reschedule)
        assertThat(rescheduled.statusCode).isEqualTo(409)
        assertThat(rescheduled.asString()).contains("withdrawal")
        assertThat(accruable()).doesNotContain(f.loan.toString())
        assertThat(beginAccrual(f).statusCode).isGreaterThanOrEqualTo(400)
        assertThat(count("SELECT count(*) FROM lending_accrual_progress WHERE loan_id = ?", f.loan)).isZero()
        // As if the retry came after the window: a new decision would now be refused.
        sql("UPDATE loan SET disbursed_at = disbursed_at - interval '30 days' WHERE id = ?", f.loan)

        val retried = step(f, "withdrawal")

        assertThat(retried.statusCode).describedAs(retried.asString()).isEqualTo(200)
        assertThat(status(f)).isEqualTo("UNWOUND")
        assertThat(booked(f, PostingKind.WITHDRAWAL_UNWIND)).isEqualByComparingTo("200.00")
        assertThat(booked(f, PostingKind.INTEREST_ACCRUAL)).isEqualByComparingTo(interest)
    }

    @Test
    fun `a withdrawal is recorded while the ledger refuses a begun accrual and a repeated request finishes both`() =
        withdrawalOutlivesARefusedAccrual { f -> assertThat(step(f, "withdrawal").statusCode).isEqualTo(200) }

    @Test
    fun `a withdrawal is recorded while the ledger refuses a begun accrual and the recovery finishes both`() =
        withdrawalOutlivesARefusedAccrual { f ->
            given().contentType("application/json").post("/test/loan-exit/${f.loan}/resume").then().statusCode(204)
        }

    private fun withdrawalOutlivesARefusedAccrual(retry: (Fixture) -> Unit) {
        val f = fixture()
        val accrual = unfinishedAccrual(f)
        ledger.failOnce += accrual.reference

        val refused = step(f, "withdrawal")

        assertThat(refused.statusCode).describedAs(refused.asString()).isEqualTo(503)
        assertThat(refused.jsonPath().getString("error")).isEqualTo("WITHDRAWAL_INCOMPLETE")
        assertThat(status(f)).isEqualTo("ACTIVE")
        val open = "SELECT principal_amount || '/' || charge_amount FROM loan_exit " +
            "WHERE loan_id = ? AND completed_at IS NULL"
        // Five days drawn earned cents, less than the 10.00 being accrued, so nothing is charged on top.
        assertThat(one(open, f.loan)).isEqualTo("200.00/0.00")
        assertThat(booked(f, PostingKind.WITHDRAWAL_UNWIND)).isZero()
        // As if the retry came after the window: a new decision would now be refused.
        sql("UPDATE loan SET disbursed_at = disbursed_at - interval '30 days' WHERE id = ?", f.loan)

        retry(f)

        assertWithdrawnWithOneAccrual(f)
    }

    @Test
    fun `an accrual posted but not marked is finished as real and the withdrawal keeps its caller's origin`() {
        val f = fixture()
        val accrual = unfinishedAccrual(f)
        ledger.post(accrual).await().indefinitely()

        given().contentType("application/json").queryParam("synthetic", true)
            .post("/test/loan-exit/${f.loan}/withdraw").then().statusCode(204)

        assertWithdrawnWithOneAccrual(f)
        assertThat(ledger.taints[accrual.reference]).containsExactly(false)
        assertThat(ledger.taints["withdraw-${f.loan}"]).containsExactly(true)
        assertThat(one("SELECT synthetic::text FROM loan_exit WHERE loan_id = ?", f.loan)).isEqualTo("true")
    }

    @Test
    fun `an open withdrawal moves an accrual of a closed accounting day into the open one`() {
        val f = fixture()
        val closed = LocalDate.now().minusDays(1)
        unfinishedAccrual(f, closed)
        ledger.closedDays += closed
        try {
            val withdrawn = step(f, "withdrawal")
            assertThat(withdrawn.statusCode).describedAs(withdrawn.asString()).isEqualTo(200)
        } finally {
            ledger.closedDays -= closed
        }

        assertWithdrawnWithOneAccrual(f)
        val bookedLater = "SELECT (booked_date > first_requested_date)::text FROM lending_accrual_progress " +
            "WHERE loan_id = ?"
        assertThat(one(bookedLater, f.loan)).isEqualTo("true")
    }

    /** An accrual the pass committed and did not confirm: 10.00 on the first installment. */
    private fun unfinishedAccrual(f: Fixture, booked: LocalDate = LocalDate.now()): LedgerPosting {
        val accrual = LedgerPosting(
            "loan:${f.loan}:inst:1:accrual",
            f.loan,
            Money.of("10.00", "EUR"),
            PostingKind.INTEREST_ACCRUAL,
            accountingDate = booked,
        )
        ledger.prepareAccrual(accrual)
        assertThat(beginAccrual(f, booked).statusCode).isEqualTo(200)
        return accrual
    }

    private fun assertWithdrawnWithOneAccrual(f: Fixture) {
        assertThat(status(f)).isEqualTo("UNWOUND")
        assertThat(booked(f, PostingKind.INTEREST_ACCRUAL)).isEqualByComparingTo("10.00")
        assertThat(booked(f, PostingKind.WITHDRAWAL_UNWIND)).isEqualByComparingTo("200.00")
        val open = "SELECT count(*) FROM lending_accrual_progress WHERE loan_id = ? AND completed_at IS NULL"
        assertThat(count(open, f.loan)).isZero()
        assertThat(count("SELECT count(*) FROM installment WHERE loan_id = ? AND interest_accrued", f.loan))
            .isEqualTo(1)
        val events = "SELECT count(*) FROM lending_outbox WHERE aggregate_id = ? " +
            "AND event_type = 'loan.interest_accrued'"
        assertThat(count(events, f.loan)).isEqualTo(1)
    }

    // --- the database's own rules ------------------------------------------------------------------

    @Test
    fun `a pod that does not know the open settlement cannot store a repayment or change the loan`() {
        val f = quoted()
        ledger.failOnce += "settle-${quoteOf(f)}-principal"
        assertThat(step(f, "settle").statusCode).isEqualTo(503)
        val repayment = "INSERT INTO loan_repayment(id, loan_id, source, idempotency_key, amount, currency, " +
            "allocation_order, debit_reference, business_date, requested_by, requested_at, status, synthetic, " +
            "next_recovery_at) VALUES (gen_random_uuid(), ?, 'AMOUNT', 'old', 1, 'EUR', 'PRINCIPAL', " +
            "gen_random_uuid()::text, current_date, 'old', now(), 'PENDING', false, now())"

        val softly = SoftAssertions()
        listOf(
            repayment,
            "UPDATE loan SET status = 'CLOSED' WHERE id = ?",
            "UPDATE loan SET version = version + 1 WHERE id = ?",
            "UPDATE installment SET paid = true WHERE loan_id = ?",
            "UPDATE installment SET settled_principal = 1 WHERE loan_id = ?",
            "UPDATE loan_exit SET principal_amount = 1 WHERE loan_id = ?",
        ).forEach { statement ->
            softly.assertThatThrownBy { sql(statement, f.loan) }.describedAs(statement)
                .isInstanceOf(SQLException::class.java)
                .hasMessageMatching("(?s).*(unfinished settlement or withdrawal|cannot be rewritten).*")
        }
        softly.assertAll()
        assertThat(step(f, "settle").statusCode).isEqualTo(200)
        assertThatThrownBy { sql("UPDATE loan_exit SET completed_at = NULL WHERE loan_id = ?", f.loan) }
            .isInstanceOf(SQLException::class.java)
    }

    // --- helpers -----------------------------------------------------------------------------------

    /** Runs [attempt] while the database refuses to move the loan on, which comes after the postings. */
    private fun failingLoanUpdate(f: Fixture, attempt: () -> Response) {
        sql(
            "CREATE FUNCTION exit_it_fail() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''injected''; END'",
        )
        sql(
            "CREATE TRIGGER exit_it_fail BEFORE UPDATE ON loan FOR EACH ROW " +
                "WHEN (NEW.id = '${f.loan}' AND NEW.status IS DISTINCT FROM OLD.status) " +
                "EXECUTE FUNCTION exit_it_fail()",
        )
        try {
            assertThat(attempt().statusCode).isGreaterThanOrEqualTo(400)
        } finally {
            sql("DROP TRIGGER exit_it_fail ON loan")
            sql("DROP FUNCTION exit_it_fail()")
        }
        assertThat(status(f)).isEqualTo("SETTLEMENT_QUOTED")
    }

    private fun settleAs(f: Fixture, synthetic: Boolean) {
        given().contentType("application/json").queryParam("synthetic", synthetic)
            .post("/test/loan-exit/${f.loan}/settle").then().statusCode(204)
    }

    private fun step(f: Fixture, path: String, body: String? = null): Response =
        given().contentType("application/json").apply { if (body != null) body(body) }
            .post("/api/v1/lending/loans/${f.loan}/$path")

    private fun repay(f: Fixture, amount: String): Response =
        given().contentType("application/json").header("Idempotency-Key", "k")
            .body("""{"amount":{"amount":"$amount","currency":{"code":"EUR"}}}""")
            .post("/api/v1/lending/loans/${f.loan}/repayments")

    private fun repayInstallment(f: Fixture) = step(f, "installments/${f.rows.first()}/repay")

    private fun accruable(): List<String> = given().contentType("application/json")
        .body("""{"day":"${LocalDate.now()}"}""").post("/test/accrual-progress/accruable").jsonPath().getList("")

    private fun beginAccrual(f: Fixture, booked: LocalDate = LocalDate.now()): Response {
        val day = LocalDate.now()
        return given().contentType("application/json")
            .body("""{"loan":"${f.loan}","installment":"${f.rows.first()}","work":"$day","booked":"$booked"}""")
            .post("/test/accrual-progress/begin")
    }

    private fun booked(f: Fixture, kind: PostingKind): BigDecimal {
        val quotes = rows("SELECT id::text FROM settlement_quote WHERE loan_id = ?", f.loan)
        return ledger.journals.values
            .filter { it.kind == kind && (quotes + f.loan.toString()).any { id -> id in it.reference } }
            .sumOf { it.amount.amount }
    }

    private fun principalBooked(f: Fixture) =
        booked(f, PostingKind.SETTLEMENT) + booked(f, PostingKind.PRINCIPAL_REPAYMENT)

    private fun quoteOf(f: Fixture) = one("SELECT id::text FROM settlement_quote WHERE loan_id = ?", f.loan)

    private fun status(f: Fixture) = one("SELECT status FROM loan WHERE id = ?", f.loan)

    private fun transitions(f: Fixture, to: String) = count(
        "SELECT count(*) FROM lending_outbox WHERE aggregate_id = ? AND event_type = 'credit.loan.transition' " +
            "AND payload::jsonb->>'toState' = ?",
        f.loan,
        to,
    )

    /** Without interest, so that what is owed is the principal and the 1 % compensation. */
    private fun quoted(): Fixture = fixture(rate = "0").also {
        assertThat(step(it, "settlement-quote").statusCode).isEqualTo(201)
    }

    private fun fixture(rate: String = "0.05"): Fixture {
        val f = Fixture(UUID.randomUUID(), List(2) { UUID.randomUUID() })
        val party = UUID.randomUUID()
        val application = UUID.randomUUID()
        val firstDue = LocalDate.now().minusDays(1)
        sql(
            "INSERT INTO loan_application(id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by, jurisdiction, product_type) " +
                "VALUES (?, ?, 200, 'EUR', ?, 2, ?, 'DISBURSED', 'exit-it', ?, 'CONSUMER_CREDIT')",
            application,
            party,
            BigDecimal(rate),
            firstDue,
            ExitTestPack.JURISDICTION,
        )
        sql(
            "INSERT INTO loan(id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status, disbursed_at) " +
                "VALUES (?, ?, ?, 200, 'EUR', ?, 2, 'ANNUITY', ?, 'ACTIVE', ?)",
            f.loan,
            application,
            party,
            BigDecimal(rate),
            firstDue,
            OffsetDateTime.now().minusDays(5),
        )
        f.rows.forEachIndexed { i, id ->
            sql(
                "INSERT INTO installment(id, loan_id, number, due_date, currency, opening_balance, principal, " +
                    "interest, payment, closing_balance) VALUES (?, ?, ?, ?, 'EUR', ?, 100, 10, 110, ?)",
                id,
                f.loan,
                i + 1,
                firstDue.plusMonths(i.toLong()),
                200 - i * 100,
                100 - i * 100,
            )
        }
        return f
    }

    private fun sql(statement: String, vararg args: Any?): Int = db.connection.use { c ->
        c.prepareStatement(statement).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeUpdate()
        }
    }

    private fun rows(statement: String, vararg args: Any): List<String> = db.connection.use { c ->
        c.prepareStatement(statement).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    private fun one(statement: String, vararg args: Any) = rows(statement, *args).single()

    private fun count(statement: String, vararg args: Any) = one(statement, *args).toInt()

    private companion object {
        const val CONCURRENT_ROUNDS = 5
    }
}

/** Settles inside the taint a trusted canary's request would carry; the real edge needs its token. */
@Path("/test/loan-exit")
class TaintedExitResource(private val service: TerminationService, private val repayments: LoanRepaymentRepository) {
    @POST
    @Path("/{loan}/settle")
    fun settle(@PathParam("loan") loan: UUID, @QueryParam("synthetic") synthetic: Boolean): Uni<Void> =
        tainted(synthetic) { service.settle(LoanId(loan), "exit-it") }

    @POST
    @Path("/{loan}/withdraw")
    fun withdraw(@PathParam("loan") loan: UUID, @QueryParam("synthetic") synthetic: Boolean): Uni<Void> =
        tainted(synthetic) { service.withdraw(LoanId(loan), "exit-it") }

    /** What the recovery job does with an exit it claimed. */
    @POST
    @Path("/{loan}/resume")
    fun resume(@PathParam("loan") loan: UUID): Uni<Void> = repayments.findOpenExit(LoanId(loan))
        .flatMap { service.resume(checkNotNull(it) { "no open exit" }) }.replaceWithVoid()

    private fun tainted(synthetic: Boolean, exit: () -> Uni<*>): Uni<Void> =
        CoroutineScope(Dispatchers.Unconfined).async {
            SyntheticTaintKafkaRail.withTaint(synthetic) {
                exit().replaceWith(Unit)
                    .onFailure(LoanExitIncompleteException::class.java).recoverWithItem(Unit).awaitSuspending()
            }
        }.asUni().replaceWithVoid()
}
