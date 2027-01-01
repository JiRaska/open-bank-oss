// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.shadow

import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.lending.infrastructure.persistence.mapper.toStateColumn
import io.restassured.RestAssured.given
import io.restassured.response.Response
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/** Loans written by SQL with a product IR pin, for the shadow's integration tests. */
class ShadowLoans(private val db: DataSource) {
    class Fixture(val loan: UUID, val party: UUID, val rows: List<UUID>)

    /** One installment of 100.00 principal and 10.00 interest per entry of [dueInDays]. */
    fun create(pin: ProductIrPin?, dueInDays: List<Int> = listOf(-40, -1, 30)): Fixture {
        val f = Fixture(UUID.randomUUID(), UUID.randomUUID(), dueInDays.map { UUID.randomUUID() })
        val application = UUID.randomUUID()
        val principal = dueInDays.size * PRINCIPAL
        val firstDue = LocalDate.now().plusDays(dueInDays.first().toLong())
        sql(
            "INSERT INTO loan_application(id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) " +
                "VALUES (?, ?, ?, 'EUR', 0.05, ?, ?, 'DISBURSED', 'shadow-it')",
            application,
            f.party,
            principal,
            dueInDays.size,
            firstDue,
        )
        val ir = pin?.identity
        sql(
            "INSERT INTO loan(id, application_id, party_id, principal, currency, nominal_annual_rate, term_periods, " +
                "method, first_due_date, status, product_ir_state, product_ir_product_code, product_ir_revision_id, " +
                "product_ir_revision_number, product_ir_version, product_ir_hash) " +
                "VALUES (?, ?, ?, ?, 'EUR', 0.05, ?, 'ANNUITY', ?, 'ACTIVE', ?, ?, ?, ?, ?, ?)",
            f.loan, application, f.party, principal, dueInDays.size, firstDue, pin.toStateColumn(),
            ir?.productCode, ir?.revisionId, ir?.revisionNumber, ir?.irVersion, ir?.revisionHash,
        )
        dueInDays.forEachIndexed { i, days ->
            val opening = principal - i * PRINCIPAL
            sql(
                "INSERT INTO installment(id, loan_id, number, due_date, currency, opening_balance, principal, " +
                    "interest, payment, closing_balance) VALUES (?, ?, ?, ?, 'EUR', ?, 100, 10, 110, ?)",
                f.rows[i],
                f.loan,
                i + 1,
                LocalDate.now().plusDays(days.toLong()),
                opening,
                opening - PRINCIPAL,
            )
        }
        return f
    }

    fun repay(f: Fixture, amount: String, key: String = "k"): Response = given().contentType("application/json")
        .header("Idempotency-Key", key)
        .body("""{"amount":{"amount":"$amount","currency":{"code":"EUR"}}}""")
        .post("/api/v1/lending/loans/${f.loan}/repayments")

    fun outcomes(f: Fixture): List<String?> = rows(
        "SELECT outcome FROM lending_product_shadow_input WHERE loan_id = ? AND status = 'DONE' ORDER BY created_at",
        f.loan,
    )

    fun count(statement: String, vararg args: Any?): Int = rows(statement, *args).single()!!.toInt()

    fun sql(statement: String, vararg args: Any?): Int = db.connection.use { c ->
        c.prepareStatement(statement).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeUpdate()
        }
    }

    fun rows(statement: String, vararg args: Any?): List<String?> = db.connection.use { c ->
        c.prepareStatement(statement).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    private companion object {
        const val PRINCIPAL = 100
    }
}
