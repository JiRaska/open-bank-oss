// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.it.TestBorrowerCreditPort
import com.openbank.lending.it.TestRecordingLedgerPostingPort
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * Drives the REAL recovery cron: a test calling the scheduled method would supply the Vert.x context the
 * scheduler does not. `%test` switches it off, this profile back on. Literals only in the profile.
 */
@QuarkusTest
@TestProfile(LoanRepaymentRecoveryIT.EverySecondProfile::class)
@TestSecurity(user = "recovery-it", roles = ["ROLE_CREDIT_RISK"])
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class LoanRepaymentRecoveryIT {
    class EverySecondProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "lending.repayment.recovery-interval" to "1s",
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.http.test-port" to "0",
        )
    }

    @Inject lateinit var db: DataSource

    @Inject lateinit var credit: TestBorrowerCreditPort

    @Inject lateinit var ledger: TestRecordingLedgerPostingPort

    @Inject lateinit var accounts: TestBorrowerAccountLookupPort

    @Inject lateinit var packs: CompliancePackRegistry

    @Inject lateinit var meters: MeterRegistry

    @Test
    fun `the cron finishes a due repayment, leaves a fresh one alone and reports the backlog`() {
        val due = pendingRepayment()
        val fresh = pendingRepayment()

        // Nothing is due yet, so several passes only count them.
        awaitUntil { gauge("openbank.lending.repayment.pending") >= 2.0 }
        assertThat(status(due)).isEqualTo("PENDING")

        update("UPDATE loan_repayment SET next_recovery_at = now() WHERE loan_id = ?", due)

        awaitUntil { status(due) == "COMPLETED" }
        assertThat(rows("SELECT settled_principal || '/' || settled_interest FROM installment WHERE loan_id = ?", due))
            .containsExactly("30.00/10.00")
        assertThat(credit.debits.keys.filter { due.toString() in it }).hasSize(1)
        assertThat(status(fresh)).isEqualTo("PENDING")
        assertThat(gauge("openbank.lending.repayment.pending.oldest.age.seconds")).isGreaterThan(0.0)
    }

    @Test
    fun `the cron finishes a due settlement, leaves a fresh one alone and reports the backlog`() {
        val due = openSettlement()
        val fresh = openSettlement()
        awaitUntil { gauge("openbank.lending.exit.open") >= 2.0 }
        assertThat(loanStatus(due)).isEqualTo("SETTLEMENT_QUOTED")

        update("UPDATE loan_exit SET next_recovery_at = now() WHERE loan_id = ?", due)

        awaitUntil { loanStatus(due) == "CLOSED" }
        assertThat(loanStatus(fresh)).isEqualTo("SETTLEMENT_QUOTED")
        assertThat(gauge("openbank.lending.exit.open.oldest.age.seconds")).isGreaterThan(0.0)
    }

    @Test
    fun `the cron finishes a due withdrawal with the amounts it was accepted with`() {
        ExitTestPack.activate(packs)
        val loan = loanOfOneDueInstallment(UUID.randomUUID())
        update(
            "UPDATE loan_application SET jurisdiction = '${ExitTestPack.JURISDICTION}', " +
                "product_type = 'CONSUMER_CREDIT' WHERE id = (SELECT application_id FROM loan WHERE id = ?)",
            loan,
        )
        update("UPDATE loan SET disbursed_at = now() - interval '5 days' WHERE id = ?", loan)
        update(
            "INSERT INTO lending_outbox(event_id, aggregate_id, event_type, payload, status, created_at, " +
                "updated_at) VALUES (?, ?, 'loan.disbursed', '{}', 'SENT', now(), now())",
            UUID.randomUUID(),
            loan,
        )
        ledger.failOnce += "withdraw-interest-$loan"
        given().contentType("application/json").post("/api/v1/lending/loans/$loan/withdrawal").then().statusCode(503)
        val interest = rows("SELECT charge_amount::text FROM loan_exit WHERE loan_id = ?", loan).single()

        // After the window has closed, so that a new decision would be refused.
        update("UPDATE loan SET disbursed_at = disbursed_at - interval '60 days' WHERE id = ?", loan)
        update("UPDATE loan_exit SET next_recovery_at = now() WHERE loan_id = ?", loan)

        awaitUntil { loanStatus(loan) == "UNWOUND" }
        assertThat(ledger.journals.getValue("withdraw-interest-$loan").amount.amount).isEqualByComparingTo(interest)
        assertThat(rows("SELECT (completed_at IS NOT NULL)::text FROM loan_exit WHERE loan_id = ?", loan))
            .containsExactly("true")
    }

    /** A settlement whose first posting failed. */
    private fun openSettlement(): UUID {
        val loan = loanOfOneDueInstallment(UUID.randomUUID())
        given().contentType("application/json").post("/api/v1/lending/loans/$loan/settlement-quote")
            .then().statusCode(201)
        val quote = rows("SELECT id::text FROM settlement_quote WHERE loan_id = ?", loan).single()
        ledger.failOnce += "settle-$quote-principal"
        given().contentType("application/json").post("/api/v1/lending/loans/$loan/settle").then().statusCode(503)
        return loan
    }

    private fun loanStatus(loan: UUID) = rows("SELECT status FROM loan WHERE id = ?", loan).single()

    /** A repayment that was debited without an answer, on a loan of one due installment. */
    private fun pendingRepayment(): UUID {
        val party = UUID.randomUUID()
        val account = UUID.randomUUID()
        accounts.known[party] = account
        val loan = loanOfOneDueInstallment(party)
        credit.silent += account
        given().contentType("application/json").header("Idempotency-Key", "k")
            .body("""{"amount":{"amount":"40.00","currency":{"code":"EUR"}}}""")
            .post("/api/v1/lending/loans/$loan/repayments").then().statusCode(503)
        credit.silent -= account
        return loan
    }

    private fun loanOfOneDueInstallment(party: UUID): UUID {
        val loan = UUID.randomUUID()
        val application = UUID.randomUUID()
        val due = LocalDate.now().minusDays(1)
        update(
            "INSERT INTO loan_application(id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) " +
                "VALUES (?, ?, 100, 'EUR', 0.05, 1, ?, 'DISBURSED', 'recovery-it')",
            application,
            party,
            due,
        )
        update(
            "INSERT INTO loan(id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status) " +
                "VALUES (?, ?, ?, 100, 'EUR', 0.05, 1, 'ANNUITY', ?, 'ACTIVE')",
            loan,
            application,
            party,
            due,
        )
        update(
            "INSERT INTO installment(id, loan_id, number, due_date, currency, opening_balance, principal, " +
                "interest, payment, closing_balance) VALUES (?, ?, 1, ?, 'EUR', 100, 100, 10, 110, 0)",
            UUID.randomUUID(),
            loan,
            due,
        )
        return loan
    }

    private fun status(loan: UUID) = rows("SELECT status FROM loan_repayment WHERE loan_id = ?", loan).single()

    private fun gauge(name: String) = meters.find(name).gauge()?.value() ?: -1.0

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (System.nanoTime() < deadline && !condition()) Thread.sleep(POLL_MILLIS)
        assertThat(condition()).describedAs("condition within the wait").isTrue()
    }

    private fun update(statement: String, vararg args: Any) = db.connection.use { c ->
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

    private companion object {
        const val WAIT_NANOS = 30_000_000_000L
        const val POLL_MILLIS = 200L
    }
}
