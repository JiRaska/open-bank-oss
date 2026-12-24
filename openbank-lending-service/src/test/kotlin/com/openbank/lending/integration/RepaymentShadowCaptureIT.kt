// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.shadow.ShadowFixtures
import com.openbank.lending.shadow.ShadowLoans
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * The shadow input commits and rolls back with the repayment (ADR-0352 phase 3), against the real schema.
 * `%test` leaves the comparator's schedule off, so a row stays exactly as it was captured.
 */
@QuarkusTest
@TestSecurity(user = "shadow-capture-it", roles = ["ROLE_CREDIT_RISK"])
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class RepaymentShadowCaptureIT {
    @Inject lateinit var db: DataSource

    @Inject lateinit var accounts: TestBorrowerAccountLookupPort

    private val loans by lazy { ShadowLoans(db) }
    private val pin = ShadowFixtures.pin(ShadowFixtures.signed(UUID.randomUUID()))

    private fun loan(pin: ProductIrPin? = this.pin) =
        loans.create(pin).also { accounts.known[it.party] = UUID.randomUUID() }

    private fun inputs(f: ShadowLoans.Fixture) =
        loans.count("SELECT count(*) FROM lending_product_shadow_input WHERE loan_id = ?", f.loan)

    private fun repayments(f: ShadowLoans.Fixture) =
        loans.count("SELECT count(*) FROM loan_repayment WHERE loan_id = ?", f.loan)

    @Test
    fun `a repayment commits with its input, in one transaction`() {
        val f = loan()

        assertThat(loans.repay(f, "40.00").statusCode).isEqualTo(201)

        assertThat(
            loans.rows(
                "SELECT concat_ws('|', i.status, i.source, i.legacy_refused, i.ir_revision_hash, i.amount, " +
                    "i.due_interest, i.due_principal, i.paid_interest, i.paid_principal) " +
                    "FROM lending_product_shadow_input i JOIN loan_repayment r ON r.id = i.repayment_id " +
                    "WHERE i.loan_id = ?",
                f.loan,
            ),
        ).containsExactly(
            "PENDING|AMOUNT|f|${pin.identity!!.revisionHash}|40.0000|20.0000|200.0000|20.0000|20.0000",
        )
        // A replay of the key decides nothing, so it captures nothing.
        assertThat(loans.repay(f, "40.00").statusCode).isEqualTo(201)
        assertThat(inputs(f)).isEqualTo(1)
        // The receipt is updated later, so its creation is compared through a row nothing touches again.
        assertThat(
            loans.rows(
                "SELECT DISTINCT i.xmin::text = a.xmin::text FROM lending_product_shadow_input i " +
                    "JOIN loan_repayment_allocation a ON a.repayment_id = i.repayment_id WHERE i.loan_id = ?",
                f.loan,
            ),
        ).containsExactly("t")
    }

    @Test
    fun `a repayment that rolls back at commit leaves no input`() {
        val f = loan()
        withTrigger(
            f,
            "CREATE CONSTRAINT TRIGGER %s AFTER INSERT ON loan_repayment DEFERRABLE INITIALLY DEFERRED " +
                "FOR EACH ROW WHEN (NEW.loan_id = '${f.loan}') EXECUTE FUNCTION %s()",
            "loan_repayment",
        ) {
            assertThat(loans.repay(f, "40.00").statusCode).isGreaterThanOrEqualTo(500)
        }

        assertThat(repayments(f)).isZero()
        assertThat(inputs(f)).isZero()
        assertThat(loans.repay(f, "40.00").statusCode).isEqualTo(201)
        assertThat(inputs(f)).isEqualTo(1)
    }

    @Test
    fun `an input that cannot be inserted takes the repayment intent with it, before any money moves`() {
        val f = loan()
        withTrigger(f, INPUT_TRIGGER, "lending_product_shadow_input") {
            assertThat(loans.repay(f, "40.00").statusCode).isGreaterThanOrEqualTo(500)
            assertThat(repayments(f)).isZero()
        }

        assertThat(loans.repay(f, "40.00").statusCode).isEqualTo(201)
    }

    @Test
    fun `a refusal is captured after its rollback, once per request, and answers the same without it`() {
        val f = loan()

        val first = loans.repay(f, "220.01")
        val again = loans.repay(f, "220.01")

        assertThat(listOf(first, again).map { it.statusCode }).containsExactly(409, 409)
        assertThat(repayments(f)).isZero()
        assertThat(
            loans.rows(
                "SELECT concat_ws('|', legacy_refused, repayment_id IS NULL, amount, due_interest, due_principal, " +
                    "paid_principal IS NULL) FROM lending_product_shadow_input WHERE loan_id = ?",
                f.loan,
            ),
        ).containsExactly("t|t|220.0100|20.0000|200.0000|t")

        withTrigger(f, INPUT_TRIGGER, "lending_product_shadow_input") {
            val uncaptured = loans.repay(f, "220.01", "another key")
            assertThat(uncaptured.statusCode).isEqualTo(409)
            assertThat(uncaptured.jsonPath().getString("error")).isEqualTo("REPAYMENT_EXCEEDS_DUE")
        }
        assertThat(inputs(f)).isEqualTo(1)
    }

    @Test
    fun `the pin is all or nothing and a verified copy cannot be changed`() {
        val f = loan()
        listOf(
            "UPDATE loan SET product_ir_hash = NULL WHERE id = ?",
            "UPDATE loan SET product_ir_state = NULL WHERE id = ?",
            "UPDATE loan SET product_ir_state = 'NONE' WHERE id = ?",
            "UPDATE loan SET product_ir_state = 'INCOMPLETE' WHERE id = ?",
            "UPDATE loan SET product_ir_state = 'OTHER' WHERE id = ?",
        ).forEach { statement ->
            assertThatThrownBy { loans.sql(statement, f.loan) }.describedAs(statement)
                .isInstanceOf(SQLException::class.java)
        }

        val revision = UUID.randomUUID()
        loans.sql(
            "INSERT INTO lending_product_revision_ir(revision_id, product_code, revision_number, ir_version, " +
                "revision_hash, ir_json, key_id, algorithm, signature, fetched_at) " +
                "VALUES (?, 'P', 1, 2, repeat('a', 64), '{}', 'k', 'a', 's', now())",
            revision,
        )
        assertThatThrownBy {
            loans.sql("UPDATE lending_product_revision_ir SET ir_json = '[]' WHERE revision_id = ?", revision)
        }.isInstanceOf(SQLException::class.java)
    }

    /** Runs [block] while an insert for this one loan fails inside the database. */
    private fun withTrigger(f: ShadowLoans.Fixture, create: String, table: String, block: () -> Unit) {
        val name = "it_fail_${f.loan.toString().replace('-', '_')}"
        loans.sql(
            "CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''synthetic failure''; END;'",
        )
        try {
            loans.sql(create.replace("%s()", "$name()").replace("%s", name).replace("%loan", f.loan.toString()))
            block()
        } finally {
            loans.sql("DROP TRIGGER IF EXISTS $name ON $table")
            loans.sql("DROP FUNCTION $name()")
        }
    }

    private companion object {
        const val INPUT_TRIGGER = "CREATE TRIGGER %s BEFORE INSERT ON lending_product_shadow_input " +
            "FOR EACH ROW WHEN (NEW.loan_id = '%loan') EXECUTE FUNCTION %s()"
    }
}
