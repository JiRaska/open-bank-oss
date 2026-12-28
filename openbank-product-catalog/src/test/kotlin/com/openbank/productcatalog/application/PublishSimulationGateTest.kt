// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.replay.ProductReplay
import com.openbank.libs.product.replay.ReplayRange
import com.openbank.productcatalog.infrastructure.replay.SyntheticPublishPortfolio
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** The ADR-0352 §11.4 simulation gate's decision table, over the real interpreter and generator. */
class PublishSimulationGateTest {

    private val permits = ReplayPermits()
    private val clock = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC)
    private val gate = PublishSimulationGate(clock, SyntheticPublishPortfolio(), FinanceProductArithmetic, permits)
    private val offeringId = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val json = checkNotNull(javaClass.getResourceAsStream("/product-ir/savings-fixed.json"))
        .readBytes().toString(Charsets.UTF_8)
    private val published = ProductIrParser.parse(json)
    private val raised = ProductIrParser.parse(json.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0350\""))
    private val noRepriceJson = json.replace(Regex(""",\s*"onParameterChange": \[[^\]]*\]"""), "")
    private val newContracts = ProductIrParser.parse(noRepriceJson)
    private val newContractsRaised =
        ProductIrParser.parse(noRepriceJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0350\""))
    private val baselineId = UUID.randomUUID()

    @Test
    fun `a first publication needs only a valid simulation`() {
        val v = gate.evaluate(offeringId, published, null, null, "EUR")
        assertThat(v.kind).isEqualTo(PublishSimulationGate.FIRST_PUBLISH)
        assertThat(v.valid).isTrue()
        assertThat(v.acknowledgementRequired).isFalse()
        assertThat(v.baselineHash).isNull()
        assertThat(v.portfolioSize).isEqualTo(PublishSimulationGate.PORTFOLIO_SIZE)
        assertThat(v.rangeFrom).isEqualTo(LocalDate.parse("2026-06-01"))
        assertThat(v.rangeTo).isEqualTo(LocalDate.parse("2027-05-31"))
        assertThat(gate.admit(v, null)).isNull()
    }

    @Test
    fun `a reprice that moves any holding requires an acknowledgement, and records it when given`() {
        val v = gate.evaluate(offeringId, raised, baselineId, published, "EUR")
        assertThat(v.kind).isEqualTo(PublishSimulationGate.REPRICE)
        assertThat(v.valid).isTrue()
        assertThat(v.identical).isFalse()
        assertThat(v.changedAccounts).isPositive()
        assertThat(v.acknowledgementRequired).isTrue()
        assertThat(v.baselineHash).isEqualTo(published.revisionHash)
        assertThat(v.candidateHash).isEqualTo(raised.revisionHash)
        assertThatThrownBy { gate.admit(v, null) }
            .isInstanceOf(PublishSimulationAcknowledgementRequiredException::class.java)
        val ack = SimulationAcknowledgement("checker-1", "rate rise reviewed")
        assertThatThrownBy { gate.admit(v, ack) }
            .isInstanceOf(PublishSimulationAcknowledgementRequiredException::class.java)
        assertThat(gate.admit(v, ack, v.reviewSha256)).isEqualTo(ack)
        listOf(
            v.copy(candidateHash = published.revisionHash),
            v.copy(baselineRevisionId = UUID.randomUUID()),
            v.copy(baselineHash = raised.revisionHash),
            v.copy(diffSha256 = "0".repeat(64)),
            v.copy(rangeFrom = v.rangeFrom.plusDays(1)),
        ).forEach { changed ->
            assertThatThrownBy { gate.admit(changed, ack, v.reviewSha256) }
                .isInstanceOf(PublishSimulationStaleException::class.java)
        }
    }

    @Test
    fun `an identical revision needs no acknowledgement`() {
        val v = gate.evaluate(offeringId, published, baselineId, published, "EUR")
        assertThat(v.kind).isEqualTo(PublishSimulationGate.REPRICE)
        assertThat(v.identical).isTrue()
        assertThat(v.changedAccounts).isZero()
        assertThat(v.acknowledgementRequired).isFalse()
    }

    @Test
    fun `a revision for new contracts only requires an acknowledgement when outcomes differ`() {
        assertThat(newContracts.revisionHash).isNotEqualTo(published.revisionHash)
        val same = gate.evaluate(offeringId, newContracts, baselineId, newContracts, "EUR")
        assertThat(same.kind).isEqualTo(PublishSimulationGate.NEW_CONTRACTS)
        assertThat(same.acknowledgementRequired).isFalse()
        val moved = gate.evaluate(offeringId, newContractsRaised, baselineId, newContracts, "EUR")
        assertThat(moved.kind).isEqualTo(PublishSimulationGate.NEW_CONTRACTS)
        assertThat(moved.identical).isFalse()
        assertThat(moved.acknowledgementRequired).isTrue()
    }

    @Test
    fun `an invalid simulation is refused even with an acknowledgement`() {
        gate.engine = PublishSimulationGate.Engine { _, _, _, _ ->
            PublishSimulationGate.Outcome(false, false, 0, 0, "{}")
        }
        val v = gate.evaluate(offeringId, published, null, null, "EUR")
        assertThat(v.valid).isFalse()
        assertThatThrownBy { gate.admit(v, SimulationAcknowledgement("checker-1", "ignore")) }
            .isInstanceOf(PublishSimulationInvalidException::class.java)
    }

    @Test
    fun `the portfolio is server-sized and a pure function of the offering and both hashes`() {
        val a = gate.evaluate(offeringId, raised, baselineId, published, "EUR")
        val b = gate.evaluate(offeringId, raised, baselineId, published, "EUR")
        assertThat(b).isEqualTo(a)
        assertThat(a.portfolioSeed)
            .isEqualTo(PublishSimulationGate.seedOf(offeringId, raised.revisionHash, published.revisionHash))
            .isNotEqualTo(PublishSimulationGate.seedOf(offeringId, raised.revisionHash, null))
            .isNotEqualTo(PublishSimulationGate.seedOf(UUID.randomUUID(), raised.revisionHash, published.revisionHash))
        val generator = SyntheticPublishPortfolio()
        val range = ReplayRange(a.rangeFrom, a.rangeTo, ZoneOffset.UTC)
        val p1 = generator.generate(a.portfolioSeed, 25, "EUR", range, listOf(published, raised))
        val p2 = generator.generate(a.portfolioSeed, 25, "EUR", range, listOf(published, raised))
        assertThat(p2).isEqualTo(p1)
        assertThat(p1.accounts).hasSize(25)
        assertThat(p1.accounts.flatMap { it.postings }).isNotEmpty()
        assertThat(p1.accounts.flatMap { it.postings }.map { it.on }).allSatisfy {
            assertThat(it).isBetween(a.rangeFrom, a.rangeTo)
        }
    }

    private fun loan(vararg order: String) = ProductIrParser.parse(
        """{"irVersion": 2, "productCode": "LOAN-TEST", "currency": "CZK",
           "repayment": {"ruleId": "repayment.order", "allocationOrder": [${order.joinToString { "\"$it\"" }}]},
           "hooks": {"prePosting": [{"ruleId": "pre.allocate", "action": {"type": "ALLOCATE_REPAYMENT"}}]}}""",
    )

    @Test
    fun `a first loan publication replays loans that are partly repaid, cleared and overpaid`() {
        val loan = loan("FEES", "PENALTY", "INTEREST", "PRINCIPAL")
        val v = gate.evaluate(offeringId, loan, null, null, "CZK")
        assertThat(v.kind).isEqualTo(PublishSimulationGate.FIRST_PUBLISH)
        assertThat(v.valid).isTrue()

        val range = ReplayRange(v.rangeFrom, v.rangeTo, ZoneOffset.UTC)
        val portfolio = SyntheticPublishPortfolio()
            .generate(v.portfolioSeed, v.portfolioSize, "CZK", range, listOf(loan))
        val result = ProductReplay(ProductInterpreter(FinanceProductArithmetic)).run(loan, portfolio, range)
        assertThat(result.conserved).isTrue()
        val stillOwed = portfolio.accounts.zip(result.accounts).map { (account, replayed) ->
            val due = checkNotNull(account.initialState.loanDue)
            val settled = replayed.posted.values.sumOf { it.credit }
            due.fees + due.penalty + due.interest + due.principal - settled
        }
        assertThat(stillOwed).allSatisfy { assertThat(it).isNotNegative() }
        assertThat(stillOwed).anySatisfy { assertThat(it).isZero() }
        assertThat(stillOwed).anySatisfy { assertThat(it).isPositive() }
        // Repayments never reach the deposit balance; only the outgoing postings do.
        assertThat(result.accounts).allSatisfy { assertThat(it.finalBalance).isNotPositive() }
        assertThat(result.accounts).anySatisfy { assertThat(it.finalBalance).isNegative() }
        assertThat(result.accounts.sumOf { it.acceptedPostings }).isGreaterThan(v.portfolioSize)
        assertThat(result.accounts.sumOf { it.rejectedPostings }).isPositive()
    }

    @Test
    fun `a changed allocation order changes outcomes and requires an acknowledgement`() {
        val interestFirst = loan("INTEREST", "FEES", "PENALTY", "PRINCIPAL")
        val v = gate.evaluate(
            offeringId,
            interestFirst,
            baselineId,
            loan("FEES", "PENALTY", "INTEREST", "PRINCIPAL"),
            "CZK",
        )
        assertThat(v.kind).isEqualTo(PublishSimulationGate.NEW_CONTRACTS)
        assertThat(v.valid).isTrue()
        assertThat(v.identical).isFalse()
        assertThat(v.changedAccounts).isPositive()
        assertThat(v.acknowledgementRequired).isTrue()
    }

    @Test
    fun `every change of the allocation order shows on some loan`() {
        fun orders(rest: List<String>): List<List<String>> =
            if (rest.isEmpty()) listOf(emptyList()) else rest.flatMap { f -> orders(rest - f).map { listOf(f) + it } }

        val revisions = orders(listOf("FEES", "PENALTY", "INTEREST", "PRINCIPAL")).map { loan(*it.toTypedArray()) }
        val range = ReplayRange(LocalDate.parse("2026-06-01"), LocalDate.parse("2027-05-31"), ZoneOffset.UTC)
        val replay = ProductReplay(ProductInterpreter(FinanceProductArithmetic))
        for (seed in 1L..3L) {
            val portfolio = SyntheticPublishPortfolio()
                .generate(seed, PublishSimulationGate.PORTFOLIO_SIZE, "CZK", range, revisions)
            val posted = revisions.map { r -> replay.run(r, portfolio, range).accounts.map { it.posted } }
            for (a in posted.indices) {
                for (b in 0 until a) {
                    assertThat(posted[a]).describedAs("seed $seed, orders $a and $b").isNotEqualTo(posted[b])
                }
            }
        }
    }

    @Test
    fun `a changed rule for outgoing postings of a loan shows too`() {
        val refusing = ProductIrParser.parse(
            """{"irVersion": 2, "productCode": "LOAN-TEST", "currency": "CZK",
               "repayment": {"ruleId": "repayment.order", "allocationOrder": ["PRINCIPAL"]},
               "hooks": {"prePosting": [
                 {"ruleId": "pre.no-overdraft", "when": {"type": "postingComparison",
                   "attribute": "PROJECTED_BALANCE", "operator": "LT", "threshold": "0.00"},
                  "action": {"type": "REJECT", "reasonCode": "INSUFFICIENT_FUNDS"}},
                 {"ruleId": "pre.allocate", "action": {"type": "ALLOCATE_REPAYMENT"}}]}}""",
        )
        val v = gate.evaluate(offeringId, refusing, baselineId, loan("PRINCIPAL"), "CZK")
        assertThat(v.valid).isTrue()
        assertThat(v.identical).isFalse()
    }

    @Test
    fun `replacing a deposit by a loan or a loan by a deposit is simulated and needs an acknowledgement`() {
        val loan = loan("FEES", "PENALTY", "INTEREST", "PRINCIPAL")
        val deposit = ProductIrParser.parse(json.replace("\"EUR\"", "\"CZK\""))
        for ((candidate, baseline) in listOf(loan to deposit, deposit to loan)) {
            val v = gate.evaluate(offeringId, candidate, baselineId, baseline, "CZK")
            assertThat(v.valid).isTrue()
            assertThat(v.acknowledgementRequired).isTrue()
        }
    }

    @Test
    fun `with every replay permit taken the gate refuses as busy and holds nothing afterwards`() {
        repeat(ReplayPermits.MAX_CONCURRENT) { permits.acquire() }
        try {
            assertThatThrownBy { gate.evaluate(offeringId, raised, baselineId, published, "EUR") }
                .isInstanceOf(BacktestBusyException::class.java)
        } finally {
            repeat(ReplayPermits.MAX_CONCURRENT) { permits.release() }
        }
        gate.engine = PublishSimulationGate.Engine { _, _, _, _ -> error("replay defect") }
        assertThatThrownBy { gate.evaluate(offeringId, raised, baselineId, published, "EUR") }
            .hasMessageContaining("replay defect")
        assertThat(permits.available).isEqualTo(ReplayPermits.MAX_CONCURRENT)
    }
}
