// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/**
 * What `GET /loans?partyId=` says a customer still owes, over real HTTP and Postgres. The customer's
 * net worth subtracts this figure, so the serialised list is the subject, not the use case.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
@TestSecurity(user = "loan-list-it", roles = ["ROLE_OPERATOR", "ROLE_API"])
class PartyLoanOutstandingIT {

    @Inject
    lateinit var dataSource: DataSource

    private val party = UUID.randomUUID()

    @Test
    fun `a loan on the book states the principal its unpaid installments still owe`() {
        val loan = loan("ACTIVE", currency = "EUR")
        // 3000.00 lent: the first installment is paid, 200.00 of the second one is repaid.
        installment(loan, 1, "EUR", settled = "1000.00", paid = true)
        installment(loan, 2, "EUR", settled = "200.00")
        installment(loan, 3, "EUR")

        val row = listed().single()

        assertThat(row.path("outstandingPrincipal").path("amount").decimalValue()).isEqualByComparingTo("1800.00")
        assertThat(row.path("outstandingPrincipal").path("currency").path("code").asText()).isEqualTo("EUR")
        // The rest of the loan is unchanged on the wire.
        assertThat(row.path("id").asText()).isEqualTo(loan.toString())
        assertThat(row.path("principal").path("amount").decimalValue()).isEqualByComparingTo("3000.00")
        assertThat(row.path("status").asText()).isEqualTo("ACTIVE")
        assertThat(row.has("loan")).isFalse()
    }

    @Test
    fun `the list and the risk engine's loan book state the same outstanding principal`() {
        val loan = loan("DELINQUENT")
        installment(loan, 1, "CZK", settled = "1000.00", paid = true)
        installment(loan, 2, "CZK")
        installment(loan, 3, "CZK")

        val listed = listed().single().path("outstandingPrincipal").path("amount").decimalValue()

        val book = json("/api/v1/lending/loan-book?asOf=${LocalDate.now(ZoneOffset.UTC)}").path("loans")
            .single { it.path("loanId").asText() == loan.toString() }
        assertThat(listed).isEqualByComparingTo("2000.00")
        assertThat(listed).isEqualByComparingTo(book.path("outstandingPrincipal").decimalValue())
    }

    @ParameterizedTest
    @ValueSource(strings = ["CLOSED", "SETTLED", "WITHDRAWN", "UNWOUND"])
    fun `a finished loan owes nothing although its schedule keeps unpaid rows`(status: String) {
        installment(loan(status), 1, "CZK")

        val owed = listed().single().path("outstandingPrincipal").path("amount")

        // An absent field also reads as decimal zero, so the figure has to be there first.
        assertThat(owed.isNumber).isTrue()
        assertThat(owed.decimalValue()).isEqualByComparingTo("0")
    }

    @Test
    fun `a written-off loan states no figure, never zero`() {
        installment(loan("WRITTEN_OFF"), 1, "CZK")

        assertThat(listed().single().path("outstandingPrincipal").isNull).isTrue()
    }

    @Test
    fun `a loan on the book without a schedule states no figure, never zero`() {
        loan("ACTIVE")

        assertThat(listed().single().path("outstandingPrincipal").isNull).isTrue()
    }

    private fun listed(): JsonNode = json("/api/v1/lending/loans?partyId=$party")

    private fun json(path: String): JsonNode =
        ObjectMapper().readTree(given().get(path).then().statusCode(200).extract().asString())

    private fun loan(status: String, currency: String = "CZK"): UUID {
        val application = UUID.randomUUID()
        val loan = UUID.randomUUID()
        sql(
            "INSERT INTO loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) VALUES ('$application', '$party', 3000.00, " +
                "'$currency', 0.060000, 3, DATE '2026-02-15', 'DISBURSED', 'loan-list-it')",
        )
        sql(
            "INSERT INTO loan (id, application_id, party_id, principal, currency, nominal_annual_rate, " +
                "term_periods, method, first_due_date, status, disbursed_at) VALUES ('$loan', '$application', " +
                "'$party', 3000.00, '$currency', 0.060000, 3, 'ANNUITY', DATE '2026-02-15', '$status', " +
                "TIMESTAMPTZ '2026-01-15 09:00:00+00')",
        )
        return loan
    }

    private fun installment(
        loan: UUID,
        number: Int,
        currency: String,
        settled: String = "0.00",
        paid: Boolean = false,
    ) = sql(
        "INSERT INTO installment (loan_id, number, due_date, currency, opening_balance, principal, interest, " +
            "payment, closing_balance, paid, paid_at, settled_principal, settled_interest) VALUES ('$loan', " +
            "$number, DATE '2026-0${number + 1}-15', '$currency', ${OPENING - number * PART}, 1000.00, 10.00, " +
            "1010.00, ${OPENING - (number + 1) * PART}, $paid, " +
            "${if (paid) "TIMESTAMPTZ '2026-02-15 09:00:00+00'" else "NULL"}, $settled, " +
            "${if (paid) "10.00" else "0.00"})",
    )

    private fun sql(statement: String) {
        dataSource.connection.use { c -> c.createStatement().use { it.executeUpdate(statement) } }
    }

    private companion object {
        const val PART = 1000
        const val OPENING = 4000
    }
}
