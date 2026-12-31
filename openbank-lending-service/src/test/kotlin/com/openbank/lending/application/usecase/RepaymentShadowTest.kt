// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.CatalogRevisionMismatchException
import com.openbank.lending.application.port.out.CatalogRevisionUnavailableException
import com.openbank.lending.application.port.out.QueuedRepaymentShadow
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.lending.domain.model.RepaymentAllocation
import com.openbank.lending.domain.model.RepaymentLine
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.shadow.FakeRevisionCatalog
import com.openbank.lending.shadow.InMemoryRevisionCopies
import com.openbank.lending.shadow.InMemoryShadowQueue
import com.openbank.lending.shadow.ShadowFixtures
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.RepaymentComponent
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Capture and comparison together, over in-memory ports: lending's real split on one side, the real loader,
 * signature check and interpreter on the other.
 */
class RepaymentShadowTest {
    private val today = LocalDate.parse("2026-03-10")
    private val clock = Clock.fixed(Instant.parse("2026-03-10T10:00:00Z"), ZoneOffset.UTC)
    private val meters = SimpleMeterRegistry()
    private val queue = InMemoryShadowQueue()
    private val copies = InMemoryRevisionCopies()
    private val catalog = FakeRevisionCatalog()
    private val capture = RepaymentShadowCapture(queue, meters)

    private fun money(v: String, currency: String = "EUR") = Money.of(v, currency)

    private fun loan(pin: ProductIrPin?, order: List<RepaymentComponent>? = null, currency: String = "EUR") = Loan(
        applicationId = LoanApplicationId.random(),
        partyId = UUID.randomUUID(),
        principal = money("300", currency),
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 3,
        periodsPerYear = 12,
        method = AmortizationMethod.ANNUITY,
        firstDueDate = LocalDate.parse("2026-02-01"),
        disbursedAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        createdAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        allocationOrder = order,
        productIr = pin,
    )

    /** Installments due 1 February, 1 March and 1 April: 100 principal and 3 interest each. */
    private fun schedule(loan: Loan, currency: String = "EUR") = (1..3).map { number ->
        LoanInstallment(
            loanId = loan.id,
            number = number,
            dueDate = LocalDate.parse("2026-01-01").plusMonths(number.toLong()),
            openingBalance = money("${400 - number * 100}", currency),
            principal = money("100", currency),
            interest = money("3", currency),
            payment = money("103", currency),
            closingBalance = money("${300 - number * 100}", currency),
        )
    }

    private fun signed(ir: String = ShadowFixtures.ir()): SignedRevisionIr =
        ShadowFixtures.signed(UUID.randomUUID(), ir).also { catalog.revisions[it.identity.revisionId] = it }

    private fun repay(loan: Loan, amount: Money, source: RepaymentSource = RepaymentSource.AMOUNT) {
        val schedule = schedule(loan, amount.currency.code)
        val order = loan.allocationOrder ?: RepaymentAllocation.DEFAULT_ORDER
        val split = RepaymentAllocation.allocate(amount, RepaymentAllocation.dueOn(today, schedule), order)
        capture.committed(loan, repayment(loan, amount, split.map { RepaymentLine(it, "ref") }, source), schedule)
            .await().indefinitely()
    }

    private fun repayment(loan: Loan, amount: Money, lines: List<RepaymentLine>, source: RepaymentSource) =
        LoanRepayment(
            id = UUID.randomUUID(), loanId = loan.id, source = source, idempotencyKey = "k", amount = amount,
            allocationOrder = RepaymentAllocation.DEFAULT_ORDER, lines = lines, debitReference = "debit",
            businessDate = today, requestedBy = "officer", requestedAt = OffsetDateTime.now(clock),
        )

    private fun refuse(loan: Loan, amount: String, key: String = "k") = capture.refused(
        capture.refusal(loan, schedule(loan), money(amount), key, today),
    ).await().indefinitely()

    private fun service(verifier: IrSignatureVerifierPort? = ShadowFixtures.signer, maxAttempts: Int = 12) =
        ProductShadowService(
            queue,
            VerifiedRevisionResolver(copies, catalog, verifier),
            RepaymentShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
            ProductShadowRecorder(meters, SHADOW_CONSUMER),
            meters,
            maxAttempts,
        )

    private fun run(service: ProductShadowService = service()) {
        runBlocking { service.runOnce(100) }
    }

    private fun outcomes() = queue.completed.values.map { it.outcome }

    private fun count(name: String, vararg tags: String): Double =
        meters.find(name).tags(*tags).counters().sumOf { it.count() }

    private fun comparedTotal() = count(ProductShadowRecorder.COMPARED)

    private fun divergedTotal() = count(ProductShadowRecorder.DIVERGED)

    // --- agreement -----------------------------------------------------------------------------------

    @Test
    fun `a partial, an exact and a multi-installment repayment agree with the IR`() {
        val loan = loan(ShadowFixtures.pin(signed()))

        listOf("4.00", "106.00", "206.00").forEach { repay(loan, money(it)) }
        run()

        assertThat(outcomes()).containsExactly("AGREED", "AGREED", "AGREED")
        assertThat(queue.completed.values).allMatch { it.eraseAmounts && it.ruleId == "pre.allocate" }
        assertThat(comparedTotal()).isEqualTo(3.0)
        assertThat(divergedTotal()).isZero()
    }

    @Test
    fun `a currency without minor units is compared at its own scale`() {
        val loan = loan(ShadowFixtures.pin(signed(ShadowFixtures.ir(currency = "JPY"))), currency = "JPY")

        repay(loan, money("104", "JPY"))
        run()

        assertThat(queue.captured.single().amount.scale()).isZero()
        assertThat(outcomes()).containsExactly("AGREED")
    }

    @Test
    fun `a refusal agrees when the IR refuses the same amount for the same reason`() {
        val loan = loan(ShadowFixtures.pin(signed()))

        refuse(loan, "206.01")
        run()

        val input = queue.captured.single()
        assertThat(input.repaymentId).isNull()
        assertThat(input.decision).isEqualTo(LegacyRepaymentDecision.ExceedsDue)
        assertThat(outcomes()).containsExactly("AGREED")
    }

    // --- divergence ----------------------------------------------------------------------------------

    @Test
    fun `another allocation order is a divergence and names the components`() {
        repay(loan(ShadowFixtures.pin(signed(ShadowFixtures.ir("PRINCIPAL,INTEREST,PENALTY,FEES")))), money("4.00"))
        run()

        val completion = queue.completed.values.single()
        assertThat(completion.outcome).isEqualTo("DIVERGED")
        assertThat(completion.divergedComponents).containsExactly("INTEREST", "PRINCIPAL")
        assertThat(completion.eraseAmounts).describedAs("kept, so it can be explained").isFalse()
        assertThat(comparedTotal()).isEqualTo(1.0)
        assertThat(divergedTotal()).isEqualTo(1.0)
    }

    @Test
    fun `money taken where the IR refuses is a divergence`() {
        val loan = loan(ShadowFixtures.pin(signed()))
        repay(loan, money("4.00"))
        val row = queue.pending.values.single()
        val nothingDue = row.input!!.due.copy(interest = BigDecimal("0.00"), principal = BigDecimal("0.00"))
        queue.pending[row.id] = row.copy(input = row.input!!.copy(due = nothingDue))
        run()

        assertThat(queue.completed.values.single().divergedComponents).containsExactly("DECISION")
    }

    @Test
    fun `a refusal the IR would have accepted is a divergence`() {
        // Lending's order pays no interest, so 200.01 is too much for it; the IR settles interest as well.
        val loan = loan(ShadowFixtures.pin(signed()), order = listOf(RepaymentComponent.PRINCIPAL))
        refuse(loan, "200.01")
        run()

        assertThat(queue.completed.values.single().divergedComponents).containsExactly("DECISION")
    }

    // --- never agreement -----------------------------------------------------------------------------

    @Test
    fun `an unknown pin, a revision without IR and an incomplete identity are separate reasons`() {
        repay(loan(null), money("4.00"))
        repay(loan(ProductIrPin.NO_IR), money("4.00"))
        repay(loan(ProductIrPin.INCOMPLETE), money("4.00"))
        run()

        assertNotCompared("PIN_UNKNOWN", "NO_IR", "PIN_INCOMPLETE")
        assertThat(catalog.calls).isZero()
        assertThat(queue.completed.values).allMatch { it.eraseAmounts }
    }

    @Test
    fun `an installment repayment is out of scope even though its split would match`() {
        repay(loan(ShadowFixtures.pin(signed())), money("206.00"), RepaymentSource.INSTALLMENT)
        run()

        assertNotCompared("OUT_OF_SCOPE")
    }

    @Test
    fun `a signature that does not verify is not compared and its copy is not kept`() {
        val good = signed()
        catalog.revisions[good.identity.revisionId] = good.copy(signature = good.signature.copy(signature = "AAAA"))
        repay(loan(ShadowFixtures.pin(good)), money("4.00"))
        run()

        assertNotCompared("VERIFICATION_FAILED")
        assertThat(copies.rows).isEmpty()
    }

    @Test
    fun `a validly signed revision that is not the pinned one is not compared`() {
        val pinned = signed()
        val id = pinned.identity.revisionId
        catalog.revisions[id] = ShadowFixtures.signed(id, ShadowFixtures.ir("PRINCIPAL,INTEREST,PENALTY,FEES"))
        repay(loan(ShadowFixtures.pin(pinned)), money("4.00"))
        run()

        assertNotCompared("VERIFICATION_FAILED")
    }

    @Test
    fun `with verification disabled nothing is compared and the catalog is not asked`() {
        repay(loan(ShadowFixtures.pin(signed())), money("4.00"))
        run(service(verifier = null))

        assertNotCompared("VERIFICATION_DISABLED")
        assertThat(catalog.calls).isZero()
    }

    @Test
    fun `an unreachable catalog is retried a bounded number of times`() {
        repay(loan(ShadowFixtures.pin(signed())), money("4.00"))
        catalog.failure = CatalogRevisionUnavailableException("down")
        val service = service(maxAttempts = 3)
        repeat(3) { run(service) }

        assertThat(queue.retried).containsExactly("REVISION_UNAVAILABLE", "REVISION_UNAVAILABLE")
        assertNotCompared("REVISION_UNAVAILABLE_EXHAUSTED")
        assertThat(queue.completed.values.single().eraseAmounts).isFalse()
    }

    @Test
    fun `an unusable catalog answer is final`() {
        repay(loan(ShadowFixtures.pin(signed())), money("4.00"))
        catalog.failure = CatalogRevisionMismatchException("another revision")
        run()

        assertNotCompared("VERIFICATION_FAILED")
    }

    @Test
    fun `a rule that reads a fact lending does not supply is refused, not evaluated`() {
        val reads = """{"ruleId":"pre.floor","when":{"attribute":"PROJECTED_BALANCE","operator":"LT",""" +
            """"threshold":"0.0000","type":"postingComparison"},""" +
            """"action":{"type":"REJECT","reasonCode":"BELOW_FLOOR"}},"""
        repay(loan(ShadowFixtures.pin(signed(ShadowFixtures.ir(firstRule = reads)))), money("4.00"))
        run()

        assertNotCompared("IR_FACT_UNSUPPORTED")
    }

    @Test
    fun `one input that cannot be evaluated does not stop the batch`() {
        val foreign = loan(ShadowFixtures.pin(signed(ShadowFixtures.ir(currency = "CZK"))))
        repay(foreign, money("4.00"))
        queue.pending[UUID(0, 1)] = QueuedRepaymentShadow(UUID(0, 1), null, 0, UUID.randomUUID())
        repay(loan(ShadowFixtures.pin(signed())), money("4.00"))
        run()

        assertThat(outcomes()).containsExactly("IR_EVALUATION_FAILED", "INPUT_UNKNOWN", "AGREED")
    }

    private fun assertNotCompared(vararg outcomes: String) {
        assertThat(outcomes()).containsExactly(*outcomes)
        assertThat(comparedTotal()).isZero()
        assertThat(divergedTotal()).isZero()
        outcomes.map { it.removeSuffix("_EXHAUSTED").lowercase() }.forEach { reason ->
            assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", reason)).describedAs(reason)
                .isEqualTo(1.0)
        }
    }

    // --- capture -------------------------------------------------------------------------------------

    @Test
    fun `the input holds what was due before the repayment and what lending paid`() {
        val loan = loan(null)
        repay(loan, money("106.00"))

        val input = queue.captured.single()
        assertThat(input.loanId).isEqualTo(loan.id.value)
        assertThat(input.businessDate).isEqualTo(today)
        assertThat(input.due.interest).isEqualTo(BigDecimal("6.00"))
        assertThat(input.due.principal).isEqualTo(BigDecimal("200.00"))
        assertThat(input.due.fees).isEqualTo(BigDecimal("0.00"))
        val paid = (input.decision as LegacyRepaymentDecision.Split).paid
        assertThat(paid.interest).isEqualTo(BigDecimal("6.00"))
        assertThat(paid.principal).isEqualTo(BigDecimal("100.00"))
    }

    @Test
    fun `an input that cannot be built is counted and does not fail the repayment`() {
        val loan = loan(null)
        val schedule = schedule(loan).map { it.copy(interest = money("3", "CZK")) }

        capture.committed(loan, repayment(loan, money("4.00"), emptyList(), RepaymentSource.AMOUNT), schedule)
            .await().indefinitely()

        assertThat(queue.captured).isEmpty()
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "input_unknown")).isEqualTo(1.0)
    }

    @Test
    fun `a refused request sent again is one decision and a refusal that cannot be stored is dropped`() {
        val loan = loan(null)
        repeat(2) { refuse(loan, "500.00") }
        assertThat(queue.captured).hasSize(1)

        queue.failure = IllegalStateException("no database")
        refuse(loan, "500.00", key = "other")
        assertThat(queue.captured).hasSize(1)
    }

    @Test
    fun `a refusal whose insert hangs is answered in time and the insert is not cancelled`() {
        var cancelled = false
        queue.stuck = Uni.createFrom().emitter<Boolean> { }.onCancellation().invoke { cancelled = true }
        val loan = loan(null)

        capture.refused(capture.refusal(loan, schedule(loan), money("500.00"), "k", today))
            .await().atMost(Duration.ofSeconds(20))

        assertThat(cancelled).describedAs("a cancelled insert abandons its session").isFalse()
    }

    @Test
    fun `an amount within what is due is not captured as a refusal`() {
        val loan = loan(null)

        assertThat(capture.refusal(loan, schedule(loan), money("206.00"), "k", today)).isNull()
    }
}
