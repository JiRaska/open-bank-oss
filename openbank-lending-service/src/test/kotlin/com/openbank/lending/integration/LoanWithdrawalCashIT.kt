// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.it.TestBorrowerCreditPort
import com.openbank.lending.it.TestRecordingLedgerPostingPort
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/** A statutory withdrawal takes the disbursed cash back before it unwinds the loan (ADR-0215 D4). */
@QuarkusTest
@TestSecurity(user = "withdrawal-it", roles = ["ROLE_CREDIT_RISK"])
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class LoanWithdrawalCashIT {
    @Inject lateinit var db: DataSource

    @Inject lateinit var credit: TestBorrowerCreditPort

    @Inject lateinit var ledger: TestRecordingLedgerPostingPort

    @Inject lateinit var accounts: TestBorrowerAccountLookupPort

    @Inject lateinit var packs: CompliancePackRegistry

    private class Fixture(val loan: UUID, val account: UUID, val party: UUID)

    @BeforeEach
    fun activatePack() = ExitTestPack.activate(packs)

    @Test
    fun `the borrower is debited principal and day interest, and the loan is unwound`() {
        val f = fixture()

        withdraw(f, expected = 200)

        val owed = BigDecimal("1000.00") + exitAmount(f, "charge_amount")
        assertThat(exitAmount(f, "charge_amount")).isGreaterThan(BigDecimal.ZERO)
        assertThat(debits(f).map { it.account }).containsOnly(f.account)
        assertThat(debits(f).single().amount.amount).isEqualByComparingTo(owed)
        assertThat(loanStatus(f)).isEqualTo("UNWOUND")
        // The collected interest clears the receivable it was recognized on.
        assertThat(ledger.journals.values.filter { f.loan.toString() in it.reference }.map { it.kind })
            .containsExactlyInAnyOrder(
                PostingKind.WITHDRAWAL_UNWIND,
                PostingKind.INTEREST_ACCRUAL,
                PostingKind.INTEREST_SETTLEMENT,
            )
    }

    @Test
    fun `a refused debit leaves the loan on the book and a repeat debits under a new reference`() {
        val f = fixture()
        credit.refusing += f.account

        withdraw(f, expected = 503)

        assertThat(loanStatus(f)).isEqualTo("ACTIVE")
        assertThat(ledger.journals.keys.filter { f.loan.toString() in it }).isEmpty()

        credit.refusing -= f.account
        withdraw(f, expected = 200)

        assertThat(loanStatus(f)).isEqualTo("UNWOUND")
        assertThat(credit.debitAttempts.filter { f.loan.toString() in it }.distinct()).hasSize(2)
        assertThat(debits(f)).hasSize(1)
    }

    @Test
    fun `an unanswered debit is retried under the same reference and taken once`() {
        val f = fixture()
        credit.silent += f.account

        withdraw(f, expected = 503)
        assertThat(loanStatus(f)).isEqualTo("ACTIVE")

        credit.silent -= f.account
        withdraw(f, expected = 200)

        assertThat(credit.debitAttempts.filter { f.loan.toString() in it }.distinct()).hasSize(1)
        assertThat(debits(f)).hasSize(1)
        assertThat(loanStatus(f)).isEqualTo("UNWOUND")
    }

    @Test
    fun `a retry uses the bound account even when it is no longer found`() {
        val f = fixture()
        credit.silent += f.account
        withdraw(f, expected = 503)

        credit.silent -= f.account
        accounts.missing += f.party
        withdraw(f, expected = 200)

        assertThat(debits(f).map { it.account }).containsExactly(f.account)
        assertThat(loanStatus(f)).isEqualTo("UNWOUND")
    }

    @Test
    fun `without a confirmed disbursement nothing is debited and the loan stays on the book`() {
        val f = fixture(disbursementConfirmed = false)

        withdraw(f, expected = 503)

        assertThat(credit.debitAttempts.filter { f.loan.toString() in it }).isEmpty()
        assertThat(loanStatus(f)).isEqualTo("ACTIVE")
    }

    @Test
    fun `a transaction already stored under the loan id alone does not stand in for the debit`() {
        val f = fixture()
        val guessable = "withdraw-cash-${f.loan}"
        credit.debits[guessable] = TestBorrowerCreditPort.Debit(
            guessable,
            f.account,
            Money.of(BigDecimal("1.00"), "EUR"),
            LocalDate.now(),
        )

        withdraw(f, expected = 200)

        val owed = BigDecimal("1000.00") + exitAmount(f, "charge_amount")
        assertThat(debits(f).filter { it.reference != guessable }.map { it.amount.amount.compareTo(owed) })
            .containsExactly(0)
    }

    private fun withdraw(f: Fixture, expected: Int) {
        given().contentType("application/json").post("/api/v1/lending/loans/${f.loan}/withdrawal")
            .then().statusCode(expected)
    }

    private fun debits(f: Fixture) = credit.debits.values.filter { f.loan.toString() in it.reference }

    private fun loanStatus(f: Fixture) = one("SELECT status FROM loan WHERE id = ?", f.loan)

    private fun exitAmount(f: Fixture, column: String) =
        BigDecimal(one("SELECT $column::text FROM loan_exit WHERE loan_id = ?", f.loan))

    /** A loan disbursed five days ago; the outbox row is what a confirmed disbursement leaves behind. */
    private fun fixture(disbursementConfirmed: Boolean = true): Fixture {
        val loan = UUID.randomUUID()
        val application = UUID.randomUUID()
        val party = UUID.randomUUID()
        val account = UUID.randomUUID()
        val due = LocalDate.now().plusDays(25)
        accounts.known[party] = account
        update(
            "INSERT INTO loan_application(id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by, jurisdiction, product_type) " +
                "VALUES (?, ?, 1000, 'EUR', 0.05, 1, ?, 'DISBURSED', 'withdrawal-it', ?, 'CONSUMER_CREDIT')",
            application,
            party,
            due,
            ExitTestPack.JURISDICTION,
        )
        update(
            "INSERT INTO loan(id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status, disbursed_at) " +
                "VALUES (?, ?, ?, 1000, 'EUR', 0.05, 1, 'ANNUITY', ?, 'ACTIVE', now() - interval '5 days')",
            loan,
            application,
            party,
            due,
        )
        update(
            "INSERT INTO installment(id, loan_id, number, due_date, currency, opening_balance, principal, " +
                "interest, payment, closing_balance) VALUES (?, ?, 1, ?, 'EUR', 1000, 1000, 4.17, 1004.17, 0)",
            UUID.randomUUID(),
            loan,
            due,
        )
        if (disbursementConfirmed) {
            update(
                "INSERT INTO lending_outbox(event_id, aggregate_id, event_type, payload, status, created_at, " +
                    "updated_at) VALUES (?, ?, 'loan.disbursed', '{}', 'SENT', now(), now())",
                UUID.randomUUID(),
                loan,
            )
        }
        return Fixture(loan, account, party)
    }

    private fun update(statement: String, vararg args: Any) = db.connection.use { c ->
        c.prepareStatement(statement).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeUpdate()
        }
    }

    private fun one(statement: String, vararg args: Any): String = db.connection.use { c ->
        c.prepareStatement(statement).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeQuery().use { r ->
                check(r.next())
                r.getString(1)
            }
        }
    }
}
