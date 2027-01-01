// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.it.TestBorrowerCreditPort
import com.openbank.lending.it.TestRecordingLedgerPostingPort
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource

/** ADR-0264 phase D over real HTTP and Postgres: rows by JDBC, postings by the recording ledger. */
@QuarkusTest
// Only the repayment request may consume the injected accrual failure for a due installment.
@TestProfile(LedgerBackfillIT.NoServicingSchedulersProfile::class)
@TestSecurity(user = "repayment-it", roles = ["ROLE_CREDIT_RISK"])
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class LoanRepaymentIT {
    @Inject lateinit var db: DataSource

    @Inject lateinit var ledger: TestRecordingLedgerPostingPort

    @Inject lateinit var credit: TestBorrowerCreditPort

    @Inject lateinit var accounts: TestBorrowerAccountLookupPort

    private class Fixture(val loan: UUID, val party: UUID, val account: UUID, val rows: List<UUID>)

    // --- the endpoint ------------------------------------------------------------------------------

    @Test
    fun `a partial repayment settles interest first and leaves the installment unpaid`() {
        val f = fixture(dueInDays = listOf(-1, 30))

        val receipt = repay(f, "40.00", "k1")

        assertThat(receipt.statusCode).describedAs(receipt.asString()).isEqualTo(201)
        assertThat(receipt.jsonPath().getString("status")).isEqualTo("COMPLETED")
        assertThat(receipt.jsonPath().getList<String>("allocations.component"))
            .containsExactly("INTEREST", "PRINCIPAL")
        assertThat(settled(f)).containsExactly("30.00/10.00/f", "0.00/0.00/f")
        assertThat(legs(f)).containsExactlyInAnyOrder("INTEREST_SETTLEMENT 10.00", "PRINCIPAL_REPAYMENT 30.00")
        assertThat(journals(f, PostingKind.INTEREST_ACCRUAL)).containsExactly("10.00")
        assertThat(debited(f)).isEqualByComparingTo("40.00")
        assertThat(facts(f)).isZero()
    }

    @Test
    fun `repaying until nothing is left closes the loan`() {
        val f = fixture(dueInDays = listOf(-40, -10))

        listOf("15.00", "100.00", "104.99", "0.01").forEachIndexed { i, amount ->
            assertThat(repay(f, amount, "k$i").statusCode).isEqualTo(201)
        }

        assertThat(settled(f)).containsExactly("100.00/10.00/t", "100.00/10.00/t")
        assertThat(one("SELECT status FROM loan WHERE id = ?", f.loan)).isEqualTo("CLOSED")
        assertThat(legTotal(f)).isEqualByComparingTo("220.00")
        assertThat(debited(f)).isEqualByComparingTo("220.00")
        assertThat(facts(f)).isEqualTo(2)
        // Recognized once per installment, whatever the number of repayments.
        assertThat(journals(f, PostingKind.INTEREST_ACCRUAL)).containsExactly("10.00", "10.00")
    }

    @Test
    fun `a late borrower with several due installments pays all interest before any principal`() {
        val f = fixture(dueInDays = listOf(-70, -40, -10, 20))

        assertThat(repay(f, "130.00", "k1").statusCode).isEqualTo(201)

        assertThat(settled(f)).containsExactly("100.00/10.00/t", "0.00/10.00/f", "0.00/10.00/f", "0.00/0.00/f")
        assertThat(facts(f)).isEqualTo(1)
    }

    @Test
    fun `the order pinned on the loan is the one used`() {
        val f = fixture(dueInDays = listOf(-1), order = "PRINCIPAL,INTEREST")

        val receipt = repay(f, "40.00", "k1")

        assertThat(receipt.jsonPath().getList<String>("allocationOrder")).containsExactly("PRINCIPAL", "INTEREST")
        assertThat(settled(f)).containsExactly("40.00/0.00/f")
        assertThat(journals(f, PostingKind.INTEREST_ACCRUAL)).isEmpty()
    }

    @Test
    fun `more than is due is refused with nothing written, debited or posted`() {
        val f = fixture(dueInDays = listOf(-1, 30))

        val refused = repay(f, "110.01", "k1")

        assertThat(refused.statusCode).isEqualTo(409)
        assertThat(refused.jsonPath().getString("error")).isEqualTo("REPAYMENT_EXCEEDS_DUE")
        assertThat(count("SELECT count(*) FROM loan_repayment WHERE loan_id = ?", f.loan)).isZero()
        assertThat(debited(f)).isZero()
        assertThat(legs(f)).isEmpty()
    }

    @Test
    fun `the same key answers the original receipt and a different amount is a conflict`() {
        val f = fixture(dueInDays = listOf(-1))
        val first = repay(f, "40.00", "k1")

        val replay = repay(f, "40.00", "k1")
        val reused = repay(f, "41.00", "k1")

        assertThat(replay.statusCode).isEqualTo(201)
        assertThat(replay.header("X-Idempotency-Replayed")).isEqualTo("true")
        assertThat(first.header("X-Idempotency-Replayed")).isNull()
        assertThat(replay.asString()).isEqualTo(first.asString())
        assertThat(reused.statusCode).isEqualTo(409)
        assertThat(reused.asString()).contains("IDEMPOTENCY_KEY_REUSED")
        assertThat(settled(f)).containsExactly("30.00/10.00/f")
        assertThat(debited(f)).isEqualByComparingTo("40.00")
        assertThat(credit.debitAttempts.filter { f.loan.toString() in it }).hasSize(1)
    }

    @Test
    fun `a failed ledger call leaves the repayment pending and the same key finishes it`() {
        val f = fixture(dueInDays = listOf(-1))
        ledger.failOnce += "loan:${f.loan}:inst:1:accrual"

        val failed = repay(f, "40.00", "k1")

        assertThat(failed.statusCode).isEqualTo(503)
        assertThat(failed.jsonPath().getString("error")).isEqualTo("REPAYMENT_INCOMPLETE")
        assertThat(one("SELECT status FROM loan_repayment WHERE loan_id = ?", f.loan)).isEqualTo("PENDING")
        assertThat(settled(f)).containsExactly("0.00/0.00/f")
        assertThat(repay(f, "10.00", "k2").jsonPath().getString("error")).isEqualTo("REPAYMENT_IN_PROGRESS")

        // Now fail between the two postings of the split: one is booked, the other is not.
        val repayment = one("SELECT id FROM loan_repayment WHERE loan_id = ?", f.loan)
        ledger.failOnce += "loan:${f.loan}:repayment:$repayment:inst:1:principal"
        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(503)
        assertThat(legs(f)).containsExactly("INTEREST_SETTLEMENT 10.00")

        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(201)

        assertThat(settled(f)).containsExactly("30.00/10.00/f")
        assertThat(legTotal(f)).isEqualByComparingTo("40.00")
        assertThat(debited(f)).isEqualByComparingTo("40.00")
        assertThat(journals(f, PostingKind.INTEREST_ACCRUAL)).containsExactly("10.00")
    }

    @Test
    fun `two concurrent repayments never settle the same due amount twice`() {
        repeat(CONCURRENT_ROUNDS) {
            val f = fixture(dueInDays = listOf(-1))

            val answers = listOf("a", "b")
                .map { key -> CompletableFuture.supplyAsync { repay(f, "110.00", key) } }.map { it.join() }

            assertThat(answers.map { it.statusCode }).containsExactlyInAnyOrder(201, 409)
            assertThat(answers.single { it.statusCode == 409 }.jsonPath().getString("error"))
                .isIn("REPAYMENT_IN_PROGRESS", "REPAYMENT_EXCEEDS_DUE", "LOAN_NOT_REPAYABLE")
            assertThat(legTotal(f)).isEqualByComparingTo("110.00")
            assertThat(debited(f)).isEqualByComparingTo("110.00")
            assertThat(settled(f)).containsExactly("100.00/10.00/t")
        }
    }

    @Test
    fun `one key sent twice at once is one repayment`() {
        repeat(CONCURRENT_ROUNDS) {
            val f = fixture(dueInDays = listOf(-1))

            val answers = List(2) { CompletableFuture.supplyAsync { repay(f, "40.00", "same") } }.map { it.join() }

            // Both may run the steps; a loser of the final write is told to retry, never to pay again.
            assertThat(answers.map { it.statusCode }).allMatch { it == 201 || it == 503 }
            assertThat(repay(f, "40.00", "same").statusCode).isEqualTo(201)
            assertThat(legTotal(f)).isEqualByComparingTo("40.00")
            assertThat(debited(f)).isEqualByComparingTo("40.00")
            assertThat(settled(f)).containsExactly("30.00/10.00/f")
        }
    }

    @Test
    fun `a refused debit is a final refusal that frees the due amount`() {
        val f = fixture(dueInDays = listOf(-1))
        credit.refusing += f.account

        val refused = repay(f, "40.00", "k1")
        credit.refusing -= f.account

        assertThat(refused.statusCode).isEqualTo(409)
        assertThat(refused.jsonPath().getString("error")).isEqualTo("DEBIT_REFUSED")
        assertThat(repay(f, "40.00", "k1").jsonPath().getString("error")).isEqualTo("DEBIT_REFUSED")
        assertThat(legs(f)).isEmpty()
        assertThat(repay(f, "110.00", "k2").statusCode).isEqualTo(201)
        assertThat(debited(f)).isEqualByComparingTo("110.00")
    }

    @Test
    fun `missing cover is known only on a later request, which then refuses and frees the loan`() {
        val f = fixture(dueInDays = listOf(-1))
        credit.undecided += f.account
        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(503)
        credit.undecided -= f.account
        credit.refusing += f.account

        assertThat(repay(f, "40.00", "k1").jsonPath().getString("error")).isEqualTo("DEBIT_REFUSED")

        credit.refusing -= f.account
        assertThat(repay(f, "110.00", "k2").statusCode).isEqualTo(201)
        assertThat(debited(f)).isEqualByComparingTo("110.00")
    }

    @Test
    fun `an accrual intent stuck on a closed day is re-dated and the repayment completes`() {
        val f = fixture(dueInDays = listOf(-1))
        ledger.failOnce += "loan:${f.loan}:inst:1:accrual"
        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(503)
        assertThat(debited(f)).isZero()
        val opened = one("SELECT requested_date FROM lending_accrual_progress WHERE loan_id = ?", f.loan)
        sql("UPDATE lending_accrual_progress SET requested_date = requested_date - 1 WHERE loan_id = ?", f.loan)
        val closed = LocalDate.parse(opened).minusDays(1)
        ledger.closedDays += closed

        try {
            assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(201)
        } finally {
            ledger.closedDays -= closed
        }

        assertThat(
            one(
                "SELECT first_requested_date || '/' || (booked_date > first_requested_date) " +
                    "FROM lending_accrual_progress WHERE loan_id = ?",
                f.loan,
            ),
        ).isEqualTo("$closed/true")
        assertThat(journals(f, PostingKind.INTEREST_ACCRUAL)).containsExactly("10.00")
        assertThat(debited(f)).isEqualByComparingTo("40.00")
    }

    @Test
    fun `a request without a key, amount or known loan is refused`() {
        val f = fixture(dueInDays = listOf(-1))

        assertThat(repay(f, "40.00", null).statusCode).isEqualTo(400)
        assertThat(repay(f, "0.00", "k1").statusCode).isEqualTo(400)
        assertThat(repay(f, "40.00", "k1", currency = "CZK").statusCode).isEqualTo(400)
        assertThat(
            given().contentType("application/json").header("Idempotency-Key", "k1")
                .post("/api/v1/lending/loans/${f.loan}/repayments").statusCode,
        ).isEqualTo(400)
        val unknown = Fixture(UUID.randomUUID(), f.party, f.account, emptyList())
        assertThat(repay(unknown, "40.00", "k1").statusCode).isEqualTo(404)
        assertThat(count("SELECT count(*) FROM loan_repayment WHERE loan_id = ?", f.loan)).isZero()
    }

    // --- what else touches a partly settled loan -----------------------------------------------------

    @Test
    fun `the installment endpoint charges only what a partial repayment left`() {
        val f = fixture(dueInDays = listOf(-1, 30))
        repay(f, "40.00", "k1")

        val paid = given().contentType("application/json")
            .post("/api/v1/lending/loans/${f.loan}/installments/${f.rows.first()}/repay")

        assertThat(paid.statusCode).describedAs(paid.asString()).isEqualTo(200)
        assertThat(paid.jsonPath().getBoolean("paid")).isTrue()
        assertThat(settled(f)).containsExactly("100.00/10.00/t", "0.00/0.00/f")
        assertThat(debited(f)).isEqualByComparingTo("110.00")
        assertThat(legTotal(f)).isEqualByComparingTo("110.00")
    }

    @Test
    fun `a settlement after a later repayment posts the principal that is left`() {
        val f = fixture(dueInDays = listOf(-1, 30))
        fun step(path: String) = given().contentType("application/json").post("/api/v1/lending/loans/${f.loan}/$path")
        val quote = step("settlement-quote")
        assertThat(quote.statusCode).describedAs(quote.asString()).isEqualTo(201)

        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(201)
        val settled = step("settle")

        assertThat(settled.statusCode).describedAs(settled.asString()).isEqualTo(200)
        // 200.00 less the 30.00 of principal repaid; the 10.00 of interest was never part of it.
        // The settlement is booked under the quote, not under the loan.
        val quoteId = rows("SELECT id::text FROM settlement_quote WHERE loan_id = ?", f.loan).single()
        val booked = ledger.journals.values.single { it.reference.startsWith("settle-$quoteId") }
        assertThat(booked.reference).isEqualTo("settle-$quoteId-principal")
        assertThat(booked.kind).isEqualTo(PostingKind.SETTLEMENT)
        assertThat(booked.amount.amount.toPlainString()).isEqualTo("170.00")
    }

    @Test
    fun `a write-off after a partial repayment derecognizes only what is left`() {
        val f = fixture(dueInDays = listOf(-1, 30))
        assertThat(repay(f, "4.00", "k1").statusCode).isEqualTo(201)
        assertThat(repay(f, "26.00", "k2").statusCode).isEqualTo(201)

        writeOff(f, 200)

        assertThat(journals(f, PostingKind.WRITE_OFF)).containsExactly("180.00")
        assertThat(journals(f, PostingKind.WRITE_OFF_INTEREST)).isEmpty()
        assertThat(repay(f, "10.00", "k3").jsonPath().getString("error")).isEqualTo("LOAN_NOT_REPAYABLE")
    }

    @Test
    fun `a write-off derecognizes the unsettled part of accrued interest`() {
        val f = fixture(dueInDays = listOf(-1, 30))
        assertThat(repay(f, "4.00", "k1").statusCode).isEqualTo(201)

        writeOff(f, 200)

        assertThat(journals(f, PostingKind.WRITE_OFF)).containsExactly("200.00")
        assertThat(journals(f, PostingKind.WRITE_OFF_INTEREST)).containsExactly("6.00")
    }

    @Test
    fun `a loan with an unfinished repayment cannot be written off until it is finished`() {
        val f = fixture(dueInDays = listOf(-1))
        ledger.failOnce += "loan:${f.loan}:inst:1:accrual"
        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(503)

        writeOff(f, 409)
        assertThat(journals(f, PostingKind.WRITE_OFF)).isEmpty()

        assertThat(repay(f, "40.00", "k1").statusCode).isEqualTo(201)
        writeOff(f, 200)
        assertThat(journals(f, PostingKind.WRITE_OFF)).containsExactly("70.00")
    }

    @Test
    fun `a loan marked as being voided takes no repayment and no write-off`() {
        val f = fixture(dueInDays = listOf(-1))
        sql("INSERT INTO loan_ledger_void VALUES (?, ?, now())", f.loan, UUID.randomUUID())

        assertThat(repay(f, "40.00", "k1").jsonPath().getString("error")).isEqualTo("LOAN_NOT_REPAYABLE")
        writeOff(f, 409)
        val delinquent = given().contentType("application/json")
            .post("/api/v1/lending/loans/${f.loan}/mark-delinquent")

        assertThat(delinquent.statusCode).describedAs(delinquent.asString()).isIn(409, 422)
        assertThat(one("SELECT status FROM loan WHERE id = ?", f.loan)).isEqualTo("ACTIVE")
        assertThat(debited(f)).isZero()
        assertThat(journalsOf(f)).isEmpty()
    }

    @Test
    fun `accrual and provisioning neither select nor start on a loan marked as being voided`() {
        val f = fixture(dueInDays = listOf(-1))
        fun probe(path: String, body: String = "{}") =
            given().contentType("application/json").body(body).post("/test/accrual-progress/$path")
        val day = LocalDate.now()
        fun accruable() = probe("accruable", """{"day":"$day"}""").jsonPath().getList<String>("")
        fun unprovisioned() = probe("unprovisioned").jsonPath().getList<String>("")
        assertThat(accruable()).contains(f.loan.toString())
        assertThat(unprovisioned()).contains(f.loan.toString())

        sql("INSERT INTO loan_ledger_void VALUES (?, ?, now())", f.loan, UUID.randomUUID())

        assertThat(accruable()).doesNotContain(f.loan.toString())
        assertThat(unprovisioned()).doesNotContain(f.loan.toString())
        // A pass that selected the installment before the mark is stopped where the intent would begin.
        val begin = probe(
            "begin",
            """{"loan":"${f.loan}","installment":"${f.rows.single()}","work":"$day","booked":"$day"}""",
        )
        assertThat(begin.statusCode).isGreaterThanOrEqualTo(400)
        assertThat(count("SELECT count(*) FROM lending_accrual_progress WHERE loan_id = ?", f.loan)).isZero()
    }

    @Test
    fun `a debit that was turned away frees the loan, one without an answer does not`() {
        val f = fixture(dueInDays = listOf(-1))
        credit.rejecting += f.account
        assertThat(repay(f, "40.00", "k1").jsonPath().getString("error")).isEqualTo("DEBIT_REFUSED")
        credit.rejecting -= f.account

        credit.silent += f.account
        assertThat(repay(f, "50.00", "k2").statusCode).isEqualTo(503)
        credit.rejecting += f.account
        assertThat(repay(f, "50.00", "k2").statusCode).isEqualTo(503)
        assertThat(one("SELECT status FROM loan_repayment WHERE loan_id = ? AND idempotency_key = 'k2'", f.loan))
            .isEqualTo("PENDING")
        credit.rejecting -= f.account
        credit.silent -= f.account

        assertThat(repay(f, "50.00", "k2").statusCode).isEqualTo(201)
        assertThat(debited(f)).isEqualByComparingTo("50.00")
        assertThat(legTotal(f)).isEqualByComparingTo("50.00")
    }

    @Test
    fun `both endpoints answer an unknown outcome with the same body and no internals`() {
        val answers = listOf(fixture(dueInDays = listOf(-1)), fixture(dueInDays = listOf(-1))).let { (a, b) ->
            credit.silent += listOf(a.account, b.account)
            listOf(
                repay(a, "40.00", "k1"),
                given().contentType("application/json")
                    .post("/api/v1/lending/loans/${b.loan}/installments/${b.rows.single()}/repay"),
            ).also { credit.silent -= setOf(a.account, b.account) }
        }

        assertThat(answers.map { it.statusCode }).containsExactly(503, 503)
        assertThat(answers.map { it.asString() }.toSet()).hasSize(1)
        assertThat(answers.first().asString()).contains("REPAYMENT_INCOMPLETE").doesNotContain("internal-host")
    }

    // --- the database's own rules --------------------------------------------------------------------

    @Test
    fun `a row marked paid by the previous version is completed, a partly settled one is refused`() {
        val f = fixture(dueInDays = listOf(-1, 30))
        sql("UPDATE installment SET paid = true WHERE id = ?", f.rows[1])
        repay(f, "40.00", "k1")

        assertThat(settled(f)).containsExactly("30.00/10.00/f", "100.00/10.00/t")
        assertThatThrownBy { sql("UPDATE installment SET paid = true WHERE id = ?", f.rows[0]) }
            .isInstanceOf(SQLException::class.java)
        assertThatThrownBy { sql("UPDATE installment SET settled_principal = 100.01 WHERE id = ?", f.rows[0]) }
            .isInstanceOf(SQLException::class.java)
    }

    @Test
    fun `a receipt and its split cannot be rewritten`() {
        val f = fixture(dueInDays = listOf(-1))
        repay(f, "40.00", "k1")

        listOf(
            "UPDATE loan_repayment SET amount = 1 WHERE loan_id = ?",
            "UPDATE loan_repayment SET status = 'PENDING', finished_at = NULL WHERE loan_id = ?",
            "UPDATE loan_repayment SET debit_confirmed_at = NULL WHERE loan_id = ?",
            "UPDATE loan_repayment_allocation SET amount = 1 WHERE repayment_id IN " +
                "(SELECT id FROM loan_repayment WHERE loan_id = ?)",
        ).forEach { statement ->
            assertThatThrownBy { sql(statement, f.loan) }.describedAs(statement).isInstanceOf(SQLException::class.java)
        }
    }

    @Test
    fun `a repayment whose debit is confirmed cannot be refused`() {
        val f = fixture(dueInDays = listOf(-1))
        fun repayInstallment() = given().contentType("application/json")
            .post("/api/v1/lending/loans/${f.loan}/installments/${f.rows.single()}/repay").statusCode
        // Posting the principal comes after the debit, so failing it leaves a confirmed debit behind.
        // This endpoint's references carry LoanId's toString; LoanRepaymentServiceTest pins that format.
        ledger.failOnce += "loan:LoanId(value=${f.loan}):inst:1:principal"
        assertThat(repayInstallment()).isEqualTo(503)
        assertThat(
            count("SELECT count(*) FROM loan_repayment WHERE loan_id = ? AND debit_confirmed_at IS NOT NULL", f.loan),
        ).isEqualTo(1)

        assertThatThrownBy {
            sql(
                "UPDATE loan_repayment SET status = 'REFUSED', finished_at = now(), refusal_code = 'X' " +
                    "WHERE loan_id = ?",
                f.loan,
            )
        }.isInstanceOf(SQLException::class.java)
        assertThat(repayInstallment()).isEqualTo(200)
    }

    // --- helpers -----------------------------------------------------------------------------------

    private fun repay(f: Fixture, amount: String, key: String?, currency: String = "EUR"): Response =
        given().contentType("application/json")
            .body("""{"amount":{"amount":"$amount","currency":{"code":"$currency"}}}""")
            .apply { if (key != null) header("Idempotency-Key", key) }
            .post("/api/v1/lending/loans/${f.loan}/repayments")

    private fun writeOff(f: Fixture, status: Int) {
        val answer = given().contentType("application/json").body("""{"writtenOffBy":"risk"}""")
            .post("/api/v1/lending/loans/${f.loan}/writeoff")
        assertThat(answer.statusCode).describedAs(answer.asString()).isEqualTo(status)
    }

    private fun journalsOf(f: Fixture) = ledger.journals.values.filter { f.loan.toString() in it.reference }

    private fun journals(f: Fixture, kind: PostingKind) =
        journalsOf(f).filter { it.kind == kind }.map { it.amount.amount.toPlainString() }

    private fun repaymentLegs(f: Fixture) = journalsOf(f)
        .filter { it.kind == PostingKind.PRINCIPAL_REPAYMENT || it.kind == PostingKind.INTEREST_SETTLEMENT }

    private fun legs(f: Fixture) = repaymentLegs(f).map { "${it.kind} ${it.amount.amount.toPlainString()}" }

    private fun legTotal(f: Fixture): BigDecimal = repaymentLegs(f).sumOf { it.amount.amount }

    private fun debited(f: Fixture): BigDecimal =
        credit.debits.values.filter { it.account == f.account }.sumOf { it.amount.amount }

    private fun settled(f: Fixture) = rows(
        "SELECT settled_principal || '/' || settled_interest || '/' || left(paid::text, 1) " +
            "FROM installment WHERE loan_id = ? ORDER BY number",
        f.loan,
    )

    private fun facts(f: Fixture) = count(
        "SELECT count(*) FROM lending_outbox WHERE aggregate_id = ? AND event_type = 'loan.exposure_fact' " +
            "AND payload::jsonb->>'kind' = 'REPAID'",
        f.loan,
    )

    /** One installment of 100.00 principal and 10.00 interest per entry. */
    private fun fixture(dueInDays: List<Int>, order: String? = null): Fixture {
        val today = LocalDate.now()
        val f = Fixture(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), dueInDays.map { UUID.randomUUID() })
        accounts.known[f.party] = f.account
        val application = UUID.randomUUID()
        val principal = dueInDays.size * PRINCIPAL
        val firstDue = today.plusDays(dueInDays.first().toLong())
        sql(
            "INSERT INTO loan_application(id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) " +
                "VALUES (?, ?, ?, 'EUR', 0.05, ?, ?, 'DISBURSED', 'repayment-it')",
            application,
            f.party,
            principal,
            dueInDays.size,
            firstDue,
        )
        sql(
            "INSERT INTO loan(id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status, allocation_order) " +
                "VALUES (?, ?, ?, ?, 'EUR', 0.05, ?, 'ANNUITY', ?, 'ACTIVE', ?)",
            f.loan,
            application,
            f.party,
            principal,
            dueInDays.size,
            firstDue,
            order,
        )
        dueInDays.forEachIndexed { i, days ->
            val opening = principal - i * PRINCIPAL
            sql(
                "INSERT INTO installment(id, loan_id, number, due_date, currency, opening_balance, principal, " +
                    "interest, payment, closing_balance) VALUES (?, ?, ?, ?, 'EUR', ?, 100, 10, 110, ?)",
                f.rows[i],
                f.loan,
                i + 1,
                today.plusDays(days.toLong()),
                opening,
                opening - PRINCIPAL,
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
        const val PRINCIPAL = 100
        const val CONCURRENT_ROUNDS = 5
    }
}
