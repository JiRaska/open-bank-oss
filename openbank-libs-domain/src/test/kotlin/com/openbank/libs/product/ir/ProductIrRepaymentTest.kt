// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.ir

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** IR v2 repayment allocation (#20317): the split, what it refuses, and that nothing else moved. */
class ProductIrRepaymentTest {

    private val json = IrFixtures.resource("loan-v2.json")
    private val loan = ProductIrParser.parse(json)
    private val order = "[\"FEES\", \"PENALTY\", \"INTEREST\", \"PRINCIPAL\"]"
    private val due = LoanDue(BigDecimal("5.00"), BigDecimal("3.00"), BigDecimal("20.00"), BigDecimal("80.00"))

    private fun repay(
        amount: String,
        ir: ProductRevisionIr = loan,
        loanDue: LoanDue? = due,
        direction: PostingDirection = PostingDirection.CREDIT,
    ): List<Instruction> = IrFixtures.interpreter.evaluate(
        ir,
        IrFixtures.state(balance = "0").copy(loanDue = loanDue),
        ProductEvent(Hook.PRE_POSTING, posting = Posting(EventKind.TRANSFER_IN, direction, BigDecimal(amount))),
        IrFixtures.clock,
    )

    private fun split(out: List<Instruction>): Map<AccountingClass, String> =
        (out.single() as Instruction.Post).lines.associate { it.accountingClass to it.amount.toPlainString() }

    @Test
    fun `a partial repayment settles components in order and stops when the money runs out`() {
        val out = repay("10.00")
        assertThat(split(out)).isEqualTo(
            mapOf(
                AccountingClass.SETTLEMENT to "10.00",
                AccountingClass.LOAN_FEE_RECEIVABLE to "5.00",
                AccountingClass.LOAN_PENALTY_RECEIVABLE to "3.00",
                AccountingClass.LOAN_INTEREST_RECEIVABLE to "2.00",
            ),
        )
        assertThat((out.single() as Instruction.Post).isBalancedPerCurrency()).isTrue()
    }

    @Test
    fun `the order is the revision's, not the interpreter's`() {
        val principalFirst = ProductIrParser.parse(json.replace(order, "[\"PRINCIPAL\", \"INTEREST\"]"))
        assertThat(split(repay("90.00", principalFirst))).isEqualTo(
            mapOf(
                AccountingClass.SETTLEMENT to "90.00",
                AccountingClass.LOAN_PRINCIPAL_RECEIVABLE to "80.00",
                AccountingClass.LOAN_INTEREST_RECEIVABLE to "10.00",
            ),
        )
    }

    @Test
    fun `repeated repayments settle the debt to exactly zero`() {
        var state = IrFixtures.state(balance = "0").copy(loanDue = due)
        for (amount in listOf("10.00", "30.00", "68.00")) {
            state = ProductStateTransition.apply(state, repay(amount, loanDue = state.loanDue), IrFixtures.day)
        }
        val left = checkNotNull(state.loanDue)
        assertThat(RepaymentComponent.entries.map { left.of(it).signum() }).containsOnly(0)
        assertThat(state.balance).isEqualByComparingTo("0")
    }

    @Test
    fun `money beyond the listed due components is rejected and nothing is posted`() {
        fun reason(out: List<Instruction>) = (out.single() as Instruction.Reject).reasonCode
        assertThat(reason(repay("108.01"))).isEqualTo("REPAYMENT_EXCEEDS_DUE")
        assertThat(repay("108.00").single()).isInstanceOf(Instruction.Post::class.java)
        val noPenalty = ProductIrParser.parse(json.replace(order, "[\"FEES\", \"INTEREST\", \"PRINCIPAL\"]"))
        assertThat(reason(repay("108.00", noPenalty))).isEqualTo("REPAYMENT_EXCEEDS_DUE")
    }

    @Test
    fun `missing balances or a non-positive repayment fail instead of passing unallocated`() {
        assertThatThrownBy { repay("1.00", loanDue = null) }.isInstanceOf(ProductEvaluationException::class.java)
        assertThatThrownBy { repay("0") }.isInstanceOf(ProductEvaluationException::class.java)
        assertThatThrownBy { due.copy(fees = BigDecimal("-0.01")) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an outgoing posting is not a repayment`() {
        assertThat(repay("10.00", direction = PostingDirection.DEBIT)).isEmpty()
    }

    @Test
    fun `the canonical form round-trips and the order is part of the hash`() {
        assertThat(ProductIrParser.parse(ProductIrCanonical.canonicalJson(loan))).isEqualTo(loan)
        val reordered = ProductIrParser.parse(json.replace("\"FEES\", \"PENALTY\"", "\"PENALTY\", \"FEES\""))
        assertThat(reordered.revisionHash).isNotEqualTo(loan.revisionHash)
        val deposit = ProductIrParser.parse(IrFixtures.resource("savings-v2.json"))
        assertThat(ProductIrCanonical.canonicalJson(deposit)).doesNotContain("repayment")
        assertThatThrownBy { ProductIrCanonical.canonicalJson(loan.copy(irVersion = 1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `schema and parser both reject structural defects`() {
        val mapper = ObjectMapper()
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(checkNotNull(javaClass.getResourceAsStream("/product-ir/v2.schema.json")))
        assertThat(schema.validate(mapper.readTree(json))).isEmpty()
        val defects = listOf(
            "[]",
            "[\"FEES\", \"FEES\"]",
            "[\"TAX\"]",
            "\"FEES\"",
            "[\"FEES\", \"PENALTY\", \"INTEREST\", \"PRINCIPAL\", \"FEES\"]",
        ).map { json.replace(order, it) } +
            json.replace(", \"allocationOrder\": $order", "") +
            json.replace("\"ruleId\": \"repayment.order\"", "\"ruleId\": \"repayment.order\", \"x\": 1")
        for (d in defects) {
            assertThat(d).isNotEqualTo(json)
            assertThat(schema.validate(mapper.readTree(d))).withFailMessage("schema accepts $d").isNotEmpty()
            assertThatThrownBy { ProductIrParser.parse(d) }.isInstanceOf(ProductIrValidationException::class.java)
        }
    }

    @Test
    fun `the parser holds the rules the schema cannot state`() {
        val rule = "{ \"ruleId\": \"pre.allocate\", \"action\": { \"type\": \"ALLOCATE_REPAYMENT\" } }"
        val section = "\"repayment\": { \"ruleId\": \"repayment.order\", \"allocationOrder\": $order },"
        val gate = "\"when\": { \"type\": \"comparison\", \"attribute\": \"BALANCE\", " +
            "\"operator\": \"GT\", \"threshold\": \"0\" },"
        val cases = mapOf(
            json.replace(rule, "") to "exactly one",
            json.replace(rule, "$rule, ${rule.replace("pre.allocate", "pre.again")}") to "exactly one",
            json.replace("\"action\"", "$gate \"action\"") to "may not have a when",
            json.replace("prePosting", "postPosting") to "prePosting only",
            json.replace(section, "") to "needs a repayment section",
            json.replace("\"irVersion\": 2", "\"irVersion\": 1") to "unknown key",
            json.replace(section, "$section \"fees\": [${fee("FEE_INCOME")}],") to "deposit terms",
        )
        for ((doc, message) in cases) {
            assertThat(doc).isNotEqualTo(json)
            assertThatThrownBy { ProductIrParser.parse(doc) }.hasMessageContaining(message)
        }
    }

    @Test
    fun `a fee may not book to a loan receivable in either version`() {
        for (fixture in listOf("savings-fixed.json", "savings-v2.json")) {
            val doc = IrFixtures.resource(fixture).replace("\"FEE_INCOME\"", "\"LOAN_FEE_RECEIVABLE\"")
            assertThat(doc).contains("LOAN_FEE_RECEIVABLE")
            assertThatThrownBy { ProductIrParser.parse(doc) }.hasMessageContaining("accountingClass")
        }
    }

    private fun fee(cls: String) = "{ \"ruleId\": \"fee.x\", \"feeCode\": \"X\", \"amount\": \"1\", " +
        "\"cadence\": \"MONTHLY\", \"accountingClass\": \"$cls\" }"
}
