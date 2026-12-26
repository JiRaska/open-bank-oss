// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.testing.product

import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.InstructionCanonical
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.IrVersion
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.ProductClock
import com.openbank.libs.product.ir.ProductEvent
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * ADR-0352 §8 determinism gate (`product-ir-determinism`), JVM half: every golden scenario is run
 * twice in this one JVM and the canonical instruction bytes — hash included — must be identical.
 * The cross-`irVersion` half checks row (1, 2) of the documented equivalence table, kind
 * `listed-differences`: every v1 golden is identical when re-tagged as v2, and each listed intentional
 * difference has its own test here.
 */
class GoldenDeterminismTest {

    private val runner = GoldenScenarioRunner()

    @TestFactory
    fun `two runs in one JVM are byte-identical`() = GoldenScenarios.names().map { name ->
        DynamicTest.dynamicTest(name) {
            val scenario = GoldenScenarios.load(name)
            val first = runner.run(scenario).map { InstructionCanonical.write(it.instructions) }
            val second = runner.run(scenario).map { InstructionCanonical.write(it.instructions) }
            assertThat(second).isEqualTo(first)
            // The revision itself re-parses to the same canonical bytes and hash.
            val reparsed = ProductIrParser.parse(ProductIrCanonical.canonicalJson(scenario.revision))
            assertThat(reparsed.revisionHash).isEqualTo(scenario.revision.revisionHash)
        }
    }

    /**
     * The cross-`irVersion` half, row (1, 2) of the equivalence table in
     * `check-product-ir-determinism.py`: IR v2 is v1 plus opt-in keys (#14210), so a v1 golden re-tagged
     * as v2 with none of them must emit the same canonical instructions once `irVersion` and
     * `revisionHash` are mapped back. Intentional v2 differences live in v2 goldens of their own.
     */
    @TestFactory
    fun `every v1 golden re-tagged as the newer irVersion is identical`(): List<DynamicTest> {
        assertThat(IrVersion.SUPPORTED).containsExactlyInAnyOrder(IrVersion.V1, IrVersion.V2)
        val v1Goldens = GoldenScenarios.names()
            .map { GoldenScenarios.load(it) }
            .filter { it.revision.irVersion == IrVersion.V1 }
        assertThat(v1Goldens).isNotEmpty()
        return v1Goldens.map { scenario ->
            DynamicTest.dynamicTest("${scenario.name} re-tagged as v2") {
                @Suppress("UNCHECKED_CAST")
                val tree = IrJson.parse(ProductIrCanonical.canonicalJson(scenario.revision)) as Map<String, Any?>
                val v2 = ProductIrParser.fromTree(tree + ("irVersion" to IrVersion.V2))
                val older = runner.run(scenario).map { InstructionCanonical.write(it.instructions) }
                val newer = runner.run(scenario.copy(revision = v2)).map {
                    assertThat(it.instructions)
                        .allMatch { i -> i.irVersion == IrVersion.V2 && i.revisionHash == v2.revisionHash }
                    InstructionCanonical.write(it.instructions)
                        .replace("\"irVersion\":${IrVersion.V2}", "\"irVersion\":${IrVersion.V1}")
                        .replace(v2.revisionHash, scenario.revision.revisionHash)
                }
                assertThat(newer).isEqualTo(older)
            }
        }
    }

    /**
     * Listed difference `running-state` of row (1, 2): IR v2 reads the balance and accrued interest as left
     * by the instructions already emitted in the same evaluation; v1 reads the snapshot. So a v1 revision
     * that capitalises and then accrues on one hook accrues on the capitalised balance once re-tagged as
     * v2. Intentional (#14210) and documented in openbank-libs/docs/product-ir.md; no golden does this.
     */
    @Test
    fun `capitalise then accrue on one hook differs between v1 and v2`() {
        val json = """
            { "irVersion": 1, "productCode": "RUN", "currency": "EUR",
              "interest": { "ruleId": "interest.base", "rateType": "FIXED", "rate": "0.0365",
                "dayCount": "ACT_365_FIXED", "accrualCadence": "DAILY", "capitalisationCadence": "MONTHLY",
                "accrualRounding": "INTEREST_ACCRUAL", "postingRounding": "LEDGER_POSTING" },
              "hooks": {
                "onOpen": [{ "ruleId": "open.run", "action": { "type": "SCHEDULE", "hook": "scheduled",
                  "tag": "RUN", "cadence": "MONTHLY" } }],
                "scheduled": [
                  { "ruleId": "run.capitalise", "trigger": "RUN", "action": { "type": "CAPITALISE_INTEREST" } },
                  { "ruleId": "run.accrue", "trigger": "RUN", "action": { "type": "ACCRUE_INTEREST" } }
                ] } }
        """.trimIndent()
        val v1 = ProductIrParser.parse(json)
        val v2 = ProductIrParser.parse(json.replace("\"irVersion\": 1", "\"irVersion\": 2"))
        val state = ProductState(
            currency = "EUR",
            balance = BigDecimal("10000.00"),
            accruedInterest = BigDecimal("100.00"),
            openedOn = LocalDate.of(2026, 1, 1),
        )
        val clock = ProductClock(Instant.parse("2026-03-31T23:00:00Z"), ZoneOffset.UTC)
        val interpreter = ProductInterpreter(FinanceProductArithmetic)
        val event = ProductEvent(Hook.SCHEDULED, tag = "RUN")
        fun accrual(rev: ProductRevisionIr) = interpreter.evaluate(rev, state, event, clock)
            .filterIsInstance<Instruction.Post>()
            .single { it.ruleId == "interest.base" }
            .lines.first().amount
        // v1: 10 000.00 x 3.65 % / 365 = 1.00; v2: (10 000.00 + 100.00 capitalised) x 3.65 % / 365 = 1.01.
        assertThat(accrual(v1)).isEqualByComparingTo("1.00")
        assertThat(accrual(v2)).isEqualByComparingTo("1.01")
    }

    /**
     * Listed difference `later-term` of row (1, 2): v1 measures an early withdrawal from the opening date,
     * so it knows the first term only; v2 measures it against [ProductState.maturesOn] (#20379).
     */
    @Test
    fun `an early withdrawal after a roll-over differs between v1 and v2`() {
        val json = """
            { "irVersion": 1, "productCode": "ROLL", "currency": "EUR",
              "termDeposit": { "ruleId": "term.main", "termMonths": 12, "maturityAction": "ROLL_OVER",
                "earlyWithdrawal": { "ruleId": "term.early", "kind": "RATE", "rate": "0.0100" } },
              "hooks": {
                "onOpen": [{ "ruleId": "open.maturity", "action": { "type": "SCHEDULE", "hook": "scheduled",
                  "tag": "MATURITY", "cadence": "AT_MATURITY" } }],
                "prePosting": [{ "ruleId": "posting.early", "action": { "type": "EARLY_WITHDRAWAL_PENALTY" } }],
                "scheduled": [{ "ruleId": "run.mature", "trigger": "MATURITY", "action": { "type": "MATURE" } }]
              } }
        """.trimIndent()
        val v1 = ProductIrParser.parse(json)
        val v2 = ProductIrParser.parse(json.replace("\"irVersion\": 1", "\"irVersion\": 2"))
        val secondTerm = ProductState(
            currency = "EUR",
            balance = BigDecimal("10000.00"),
            accruedInterest = BigDecimal.ZERO,
            openedOn = LocalDate.of(2025, 1, 1),
            maturesOn = LocalDate.of(2027, 1, 1),
        )
        val clock = ProductClock(Instant.parse("2026-02-01T10:00:00Z"), ZoneOffset.UTC)
        val withdrawal = ProductEvent(
            Hook.PRE_POSTING,
            posting = Posting(EventKind.WITHDRAWAL, PostingDirection.DEBIT, BigDecimal("1000.00")),
        )
        val interpreter = ProductInterpreter(FinanceProductArithmetic)
        fun penalties(rev: ProductRevisionIr) =
            interpreter.evaluate(rev, secondTerm, withdrawal, clock).filterIsInstance<Instruction.Post>()
        assertThat(penalties(v1)).isEmpty()
        assertThat(penalties(v2)).hasSize(1)
    }
}
