// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.lending.application.port.out.CatalogRevisionIrPort
import com.openbank.lending.application.port.out.CatalogRevisionUnavailableException
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.shadow.ShadowFixtures
import com.openbank.lending.shadow.ShadowLoans
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/**
 * ADR-0352 phase 3 from the HTTP repayment to the recorded outcome, driven by the REAL schedule: a test
 * calling the scheduled method would supply the Vert.x context the scheduler does not (#2148, #2187).
 */
@QuarkusTest
@TestProfile(ProductShadowSchedulerIT.FastShadowProfile::class)
@TestSecurity(user = "shadow-it", roles = ["ROLE_CREDIT_RISK"])
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class ProductShadowSchedulerIT {
    /** Literals only: the profile loads in another classloader than the test. */
    class FastShadowProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.lending.product-shadow.every" to "1s",
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.http.test-port" to "0",
        )

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(SignedRevisions::class.java)
    }

    /** Signs whichever revision is asked for, except the two that must fail. */
    @Alternative
    @ApplicationScoped
    class SignedRevisions : CatalogRevisionIrPort {
        override suspend fun fetch(revisionId: UUID): SignedRevisionIr = when (revisionId) {
            DOWN -> throw CatalogRevisionUnavailableException("synthetic outage")
            TAMPERED -> copyOf(revisionId).let { it.copy(signature = it.signature.copy(signature = "AAAA")) }
            else -> copyOf(revisionId)
        }
    }

    @Inject lateinit var db: DataSource

    @Inject lateinit var accounts: TestBorrowerAccountLookupPort

    private val loans by lazy { ShadowLoans(db) }

    private fun loan(pin: ProductIrPin?) = loans.create(pin).also { accounts.known[it.party] = UUID.randomUUID() }

    private fun pinned(revision: UUID) = loan(ShadowFixtures.pin(copyOf(revision)))

    private fun repaid(f: ShadowLoans.Fixture, amount: String, key: String = "k") {
        val answer = loans.repay(f, amount, key)
        assertThat(answer.statusCode).describedAs(answer.asString()).isEqualTo(201)
    }

    private fun awaitOutcomes(f: ShadowLoans.Fixture, vararg expected: String) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (System.nanoTime() < deadline && loans.outcomes(f).size < expected.size) Thread.sleep(POLL_MILLIS)
        assertThat(loans.outcomes(f)).containsExactly(*expected)
    }

    @Test
    fun `partial, multi-installment and exact repayments and a refusal agree with the signed IR`() {
        val f = pinned(AGREEING)

        repaid(f, "4.00", "partial")
        repaid(f, "130.00", "across installments")
        assertThat(loans.repay(f, "86.01", "too much").jsonPath().getString("error")).isEqualTo("REPAYMENT_EXCEEDS_DUE")
        repaid(f, "86.00", "all that is due")

        awaitOutcomes(f, "AGREED", "AGREED", "AGREED", "AGREED")
        assertThat(
            loans.count(
                "SELECT count(*) FROM lending_product_shadow_input WHERE loan_id = ? AND amount IS NOT NULL",
                f.loan,
            ),
        ).describedAs("amounts are erased once the two sides agree").isZero()
        assertThat(
            loans.rows("SELECT revision_hash FROM lending_product_revision_ir WHERE revision_id = ?", AGREEING),
        ).containsExactly(copyOf(AGREEING).identity.revisionHash)
    }

    @Test
    fun `an IR with another allocation order diverges and keeps the amounts`() {
        val f = pinned(REORDERED)

        repaid(f, "40.00")

        awaitOutcomes(f, "DIVERGED")
        assertThat(
            loans.rows(
                "SELECT diverged_components || ' ' || rule_id || ' ' || due_interest || ' ' || paid_interest " +
                    "FROM lending_product_shadow_input WHERE loan_id = ?",
                f.loan,
            ),
        ).containsExactly("INTEREST,PRINCIPAL pre.allocate 20.0000 20.0000")
    }

    @Test
    fun `what cannot be compared says why`() {
        val unknown = loan(null).also { repaid(it, "40.00") }
        val none = loan(ProductIrPin.NO_IR).also { repaid(it, "40.00") }
        val incomplete = loan(ProductIrPin.INCOMPLETE).also { repaid(it, "40.00") }
        val tampered = pinned(TAMPERED).also { repaid(it, "40.00") }
        val installment = pinned(AGREEING).also {
            given().contentType("application/json")
                .post("/api/v1/lending/loans/${it.loan}/installments/${it.rows.first()}/repay")
                .then().statusCode(200)
        }

        awaitOutcomes(unknown, "PIN_UNKNOWN")
        awaitOutcomes(none, "NO_IR")
        awaitOutcomes(incomplete, "PIN_INCOMPLETE")
        awaitOutcomes(tampered, "VERIFICATION_FAILED")
        awaitOutcomes(installment, "OUT_OF_SCOPE")
        assertThat(
            loans.count("SELECT count(*) FROM lending_product_revision_ir WHERE revision_id = ?", TAMPERED),
        ).isZero()
    }

    @Test
    fun `an unreachable catalog leaves the repayment complete and its input waiting`() {
        val f = pinned(DOWN)

        repaid(f, "40.00")

        val waiting = "SELECT count(*) FROM lending_product_shadow_input WHERE loan_id = ? AND status = 'PENDING' " +
            "AND attempts = 1 AND outcome = 'REVISION_UNAVAILABLE' AND next_attempt_at > now()"
        val deadline = System.nanoTime() + WAIT_NANOS
        while (System.nanoTime() < deadline && loans.count(waiting, f.loan) == 0) Thread.sleep(POLL_MILLIS)
        assertThat(loans.count(waiting, f.loan)).isEqualTo(1)
        assertThat(loans.rows("SELECT status FROM loan_repayment WHERE loan_id = ?", f.loan))
            .containsExactly("COMPLETED")
    }

    @Test
    fun `expired amounts are erased by the schedule and an unfinished input is closed`() {
        val f = pinned(DOWN)
        repaid(f, "40.00")

        loans.sql(
            "UPDATE lending_product_shadow_input SET created_at = now() - interval '31 days', status = 'PENDING', " +
                "claimed_at = NULL, next_attempt_at = now() + interval '1 day' WHERE loan_id = ?",
            f.loan,
        )

        awaitOutcomes(f, "FACTS_EXPIRED")
        assertThat(
            loans.count(
                "SELECT count(*) FROM lending_product_shadow_input WHERE loan_id = ? AND num_nonnulls(amount, " +
                    "due_fees, due_penalty, due_interest, due_principal, " +
                    "paid_fees, paid_penalty, paid_interest, paid_principal) = 0",
                f.loan,
            ),
        ).isEqualTo(1)
    }

    private companion object {
        val AGREEING: UUID = UUID.fromString("00000000-2222-4000-8000-000000000201")
        val REORDERED: UUID = UUID.fromString("00000000-2222-4000-8000-000000000202")
        val TAMPERED: UUID = UUID.fromString("00000000-2222-4000-8000-000000000203")
        val DOWN: UUID = UUID.fromString("00000000-2222-4000-8000-000000000204")
        const val WAIT_NANOS = 60_000_000_000L
        const val POLL_MILLIS = 200L

        fun copyOf(revision: UUID) = ShadowFixtures.signed(
            revision,
            if (revision == REORDERED) ShadowFixtures.ir("PRINCIPAL,INTEREST,PENALTY,FEES") else ShadowFixtures.ir(),
        )
    }
}
