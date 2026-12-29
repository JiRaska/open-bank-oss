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
import java.time.ZoneOffset

/**
 * IR v2 (#14210): capitalisation rounding mode, final residue write-off, bounded scheduled fee —
 * and the other half of the contract, that none of it reaches a v1 revision.
 */
class ProductIrV2Test {

    private val interpreter = IrFixtures.interpreter
    private val clock = IrFixtures.clock
    private val savingsV2Json = IrFixtures.resource("savings-v2.json")
    private val termV2Json = IrFixtures.resource("term-deposit-v2.json")
    private val savingsV2 = ProductIrParser.parse(savingsV2Json)
    private val termV2 = ProductIrParser.parse(termV2Json)

    private fun posts(i: List<Instruction>) = i.filterIsInstance<Instruction.Post>()

    private fun accruedAfter(state: ProductState, out: List<Instruction>) =
        ProductStateTransition.apply(state, out, IrFixtures.day).accruedInterest

    // --- version lifecycle -----------------------------------------------------------------------

    @Test
    fun `both irVersions are supported and a third is not`() {
        assertThat(IrVersion.SUPPORTED).containsExactlyInAnyOrder(IrVersion.V1, IrVersion.V2)
        val v3 = savingsV2Json.replace("\"irVersion\": 2", "\"irVersion\": 3")
        assertThatThrownBy { ProductIrParser.parse(v3) }
            .isInstanceOf(ProductIrValidationException::class.java)
            .hasMessageContaining("unsupported irVersion 3")
    }

    @Test
    fun `a v1 document may not carry any v2 key`() {
        val v1 = IrFixtures.savingsJson
        val withCapRounding = v1.replace(
            "\"postingRounding\": \"LEDGER_POSTING\",",
            "\"postingRounding\": \"LEDGER_POSTING\", \"capitalisationRounding\": \"DOWN\",",
        )
        val withResidue = v1.replace(
            "\"postingRounding\": \"LEDGER_POSTING\",",
            "\"postingRounding\": \"LEDGER_POSTING\", \"finalResidue\": \"WRITE_OFF\",",
        )
        val withFloor = v1.replace(
            "\"accountingClass\": \"FEE_INCOME\",",
            "\"accountingClass\": \"FEE_INCOME\", \"floor\": \"0\",",
        )
        val cases = listOf(
            withCapRounding to "capitalisationRounding",
            withResidue to "finalResidue",
            withFloor to "floor",
        )
        for ((doc, key) in cases) {
            assertThat(doc).isNotEqualTo(v1)
            assertThatThrownBy { ProductIrParser.parse(doc) }.hasMessageContaining("$key: unknown key")
        }
    }

    @Test
    fun `a v1 canonical form names no v2 key, and a v1 model holding a v2 value cannot be hashed`() {
        val canonical = ProductIrCanonical.canonicalJson(IrFixtures.savings())
        assertThat(canonical).doesNotContain("capitalisationRounding", "finalResidue", "\"floor\"")
        val v1 = IrFixtures.savings()
        val smuggled = v1.copy(interest = v1.interest!!.copy(finalResidue = FinalResidue.WRITE_OFF))
        assertThatThrownBy { ProductIrCanonical.canonicalJson(smuggled) }.hasMessageContaining("need irVersion 2")
        val floored = IrFixtures.savings().let { it.copy(fees = it.fees.map { f -> f.copy(floor = BigDecimal.ZERO) }) }
        assertThatThrownBy { ProductIrCanonical.canonicalJson(floored) }.hasMessageContaining("needs irVersion 2")
    }

    @Test
    fun `v2 canonical form writes the defaults, so an absent key and its default are one revision`() {
        val explicit = ProductIrParser.parse(termV2Json.replace("\"capitalisationRounding\": \"HALF_UP\",", ""))
        assertThat(explicit.revisionHash).isEqualTo(termV2.revisionHash)
        val canonical = ProductIrCanonical.canonicalJson(termV2)
        assertThat(canonical).contains("\"capitalisationRounding\":\"HALF_UP\"", "\"finalResidue\":\"WRITE_OFF\"")
        assertThat(ProductIrParser.parse(canonical).revisionHash).isEqualTo(termV2.revisionHash)
        // Authoring scale does not matter: floor 0.00 and 0 are one revision.
        assertThat(ProductIrParser.parse(savingsV2Json.replace("\"floor\": \"0.00\"", "\"floor\": 0")).revisionHash)
            .isEqualTo(savingsV2.revisionHash)
    }

    @Test
    fun `v2 golden revision hashes are pinned`() {
        assertThat(savingsV2.revisionHash).isEqualTo(SAVINGS_V2_HASH)
        assertThat(termV2.revisionHash).isEqualTo(TERM_DEPOSIT_V2_HASH)
    }

    @Test
    fun `the v2 schema and the parser agree on the v2 fixtures and on the v2 rejections`() {
        val mapper = ObjectMapper()
        val v2Schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(checkNotNull(javaClass.getResourceAsStream("/product-ir/v2.schema.json")))
        val v1Schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(checkNotNull(javaClass.getResourceAsStream("/product-ir/v1.schema.json")))
        for (doc in listOf(savingsV2Json, termV2Json)) {
            assertThat(v2Schema.validate(mapper.readTree(doc))).isEmpty()
            assertThat(v1Schema.validate(mapper.readTree(doc))).isNotEmpty()
        }
        val defects = listOf(
            savingsV2Json.replace("\"DOWN\"", "\"HALF_EVEN\""),
            savingsV2Json.replace("\"WRITE_OFF\"", "\"SWEEP\""),
            savingsV2Json.replace("\"floor\": \"0.00\"", "\"floor\": \"0.00001\""),
        )
        for (d in defects) {
            assertThat(d).isNotEqualTo(savingsV2Json)
            assertThat(v2Schema.validate(mapper.readTree(d))).isNotEmpty()
            assertThat(runCatching { ProductIrParser.parse(d) }.isFailure).isTrue()
        }
        assertThatThrownBy { ProductIrParser.parse(savingsV2Json.replace("\"floor\": \"0.00\"", "\"floor\": \"-1\"")) }
            .hasMessageContaining("floor: must not be negative")
    }

    // --- capitalisation rounding -----------------------------------------------------------------

    @Test
    fun `DOWN capitalises whole accrued cents only and carries a non-negative remainder`() {
        val state = IrFixtures.state(accrued = "12.345678")
        val out = interpreter.evaluate(savingsV2, state, ProductEvent(Hook.SCHEDULED, tag = "CAPITALISATION"), clock)
        assertThat(posts(out).single().lines.first().amount).isEqualByComparingTo("12.34")
        assertThat(accruedAfter(state, out)).isEqualByComparingTo("0.005678")

        // The same accrual under HALF_UP (v1 behaviour) posts the cent that has not accrued yet.
        val halfUp = savingsV2.copy(
            interest = savingsV2.interest!!.copy(capitalisationRounding = CapitalisationRounding.HALF_UP),
        )
        val outHalfUp = interpreter.evaluate(halfUp, state, ProductEvent(Hook.SCHEDULED, tag = "CAPITALISATION"), clock)
        assertThat(posts(outHalfUp).single().lines.first().amount).isEqualByComparingTo("12.35")
        assertThat(accruedAfter(state, outHalfUp)).isEqualByComparingTo("-0.004322")
    }

    @Test
    fun `a periodic capitalisation is not final, so it never writes off`() {
        val state = IrFixtures.state(accrued = "0.004")
        val out = interpreter.evaluate(savingsV2, state, ProductEvent(Hook.SCHEDULED, tag = "CAPITALISATION"), clock)
        assertThat(out).isEmpty()
    }

    // --- final residue ---------------------------------------------------------------------------

    @Test
    fun `onClose capitalisation writes off a positive residue so accrued ends at exactly zero`() {
        val state = IrFixtures.state(accrued = "12.345678")
        val out = interpreter.evaluate(savingsV2, state, ProductEvent(Hook.ON_CLOSE), clock)
        assertThat(posts(out).map { it.narrative })
            .containsExactly("interest capitalisation", "interest residue write-off")
        val writeOff = posts(out)[1]
        assertThat(writeOff.ruleId).isEqualTo("close.capitalise")
        assertThat(writeOff.lines.map { Triple(it.accountingClass, it.direction, it.amount) }).containsExactly(
            Triple(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.DEBIT, BigDecimal("0.005678")),
            Triple(AccountingClass.INTEREST_EXPENSE, PostingDirection.CREDIT, BigDecimal("0.005678")),
        )
        assertThat(accruedAfter(state, out).signum()).isZero()
    }

    @Test
    fun `maturity under HALF_UP books the over-posted residue as expense, accrued ends at zero`() {
        val state = IrFixtures.state(accrued = "41.096", openedOn = IrFixtures.day.minusMonths(12))
        val out = interpreter.evaluate(termV2, state, ProductEvent(Hook.SCHEDULED, tag = "MATURITY"), clock)
        assertThat(posts(out)[0].lines.first().amount).isEqualByComparingTo("41.10")
        assertThat(posts(out)[1].lines.map { Triple(it.accountingClass, it.direction, it.amount) }).containsExactly(
            Triple(AccountingClass.INTEREST_EXPENSE, PostingDirection.DEBIT, BigDecimal("0.004")),
            Triple(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.CREDIT, BigDecimal("0.004")),
        )
        assertThat(out).allMatch { it.irVersion == 2 && it.revisionHash == termV2.revisionHash }
        assertThat(accruedAfter(state, out).signum()).isZero()
    }

    @Test
    fun `a residue below one cent is still written off when nothing can be posted`() {
        val state = IrFixtures.state(accrued = "0.003", openedOn = IrFixtures.day.minusMonths(12))
        val out = interpreter.evaluate(termV2, state, ProductEvent(Hook.SCHEDULED, tag = "MATURITY"), clock)
        assertThat(posts(out).map { it.narrative }).containsExactly("interest residue write-off")
        assertThat(accruedAfter(state, out).signum()).isZero()
    }

    @Test
    fun `a roll-over maturity is not final and carries the residue`() {
        val rollOver = termV2.copy(termDeposit = termV2.termDeposit!!.copy(maturityAction = MaturityAction.ROLL_OVER))
        val state = IrFixtures.state(accrued = "41.096", openedOn = IrFixtures.day.minusMonths(12))
        val out = interpreter.evaluate(rollOver, state, ProductEvent(Hook.SCHEDULED, tag = "MATURITY"), clock)
        assertThat(posts(out).map { it.narrative }).containsExactly("interest capitalisation")
        assertThat(accruedAfter(state, out)).isEqualByComparingTo("-0.004")
    }

    @Test
    fun `a withdrawal in the second term is early again after a roll-over`() {
        val rollOver = termV2.copy(termDeposit = termV2.termDeposit!!.copy(maturityAction = MaturityAction.ROLL_OVER))
        val opened = IrFixtures.day.minusMonths(rollOver.termDeposit!!.termMonths.toLong())
        val firstTerm = IrFixtures.state(openedOn = opened)
        val rolled = ProductStateTransition.apply(
            firstTerm,
            interpreter.evaluate(rollOver, firstTerm, ProductEvent(Hook.SCHEDULED, tag = "MATURITY"), clock),
            IrFixtures.day,
        )
        val withdrawal = ProductEvent(
            Hook.PRE_POSTING,
            posting = Posting(EventKind.WITHDRAWAL, PostingDirection.DEBIT, BigDecimal("1000.00")),
        )
        val nextDay = ProductClock(clock.now.plusSeconds(86_400), clock.zone)
        val secondMaturity = IrFixtures.day.plusMonths(rollOver.termDeposit!!.termMonths.toLong())
        val atMaturity = ProductClock(secondMaturity.atTime(10, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

        assertThat(rolled.maturesOn).isEqualTo(secondMaturity)
        assertThat(posts(interpreter.evaluate(rollOver, rolled, withdrawal, nextDay)).map { it.narrative })
            .containsExactly("early-withdrawal penalty")
        assertThat(posts(interpreter.evaluate(rollOver, rolled, withdrawal, atMaturity))).isEmpty()
        // v1 semantics are frozen: it knows the first term only.
        val v1 = rollOver.copy(irVersion = 1)
        assertThat(posts(interpreter.evaluate(v1, rolled, withdrawal, nextDay))).isEmpty()
    }

    @Test
    fun `an AT_MATURITY schedule after a roll-over in one evaluation uses the new term`() {
        val mature = """{ "ruleId": "scheduled.mature", "trigger": "MATURITY", "action": { "type": "MATURE" } }"""
        val notice = """{ "ruleId": "scheduled.notice", "trigger": "MATURITY", "action":
            { "type": "SCHEDULE", "hook": "scheduled", "tag": "NOTICE", "cadence": "AT_MATURITY" } },
            { "ruleId": "scheduled.notify", "trigger": "NOTICE", "action":
            { "type": "NOTIFY", "templateId": "maturity.notice" } }"""
        assertThat(termV2Json).contains(mature)
        val rollOver = ProductIrParser.parse(
            termV2Json.replace("\"maturityAction\": \"CAPITALISE\"", "\"maturityAction\": \"ROLL_OVER\"")
                .replace(mature, "$mature, $notice"),
        )
        val termMonths = rollOver.termDeposit!!.termMonths.toLong()
        val state = IrFixtures.state(openedOn = IrFixtures.day.minusMonths(termMonths))

        val out = interpreter.evaluate(rollOver, state, ProductEvent(Hook.SCHEDULED, tag = "MATURITY"), clock)

        val secondMaturity = IrFixtures.day.plusMonths(termMonths)
        assertThat(out.filterIsInstance<Instruction.Schedule>().map { it.tag to it.at })
            .containsExactly("MATURITY" to secondMaturity, "NOTICE" to secondMaturity)
        assertThat(ProductStateTransition.apply(state, out, IrFixtures.day).maturesOn).isEqualTo(secondMaturity)
    }

    @Test
    fun `PAY_OUT pays the posted interest, never the written-off residue`() {
        val payOut = termV2.copy(termDeposit = termV2.termDeposit!!.copy(maturityAction = MaturityAction.PAY_OUT))
        val state = IrFixtures.state(accrued = "41.096", openedOn = IrFixtures.day.minusMonths(12))
        val out = interpreter.evaluate(payOut, state, ProductEvent(Hook.SCHEDULED, tag = "MATURITY"), clock)
        val settle = posts(out).single { it.narrative == "maturity pay-out" }
        assertThat(settle.lines.first().amount).isEqualByComparingTo("10041.10")
        val after = ProductStateTransition.apply(state, out, IrFixtures.day)
        assertThat(after.accruedInterest.signum()).isZero()
        assertThat(after.balance.signum()).isZero()
    }

    // --- bounded fee -----------------------------------------------------------------------------

    @Test
    fun `a dormant account holding less than the fee is charged down to the floor and the rest is reported`() {
        val state = IrFixtures.state(balance = "1.20")
        val out = interpreter.evaluate(savingsV2, state, ProductEvent(Hook.SCHEDULED, tag = "FEE_MAINT"), clock)
        assertThat(posts(out).single().lines.first().amount).isEqualByComparingTo("1.20")
        assertThat(out.filterIsInstance<Instruction.Notify>().single()).isEqualTo(
            Instruction.Notify(
                "scheduled.fee",
                savingsV2.revisionHash,
                2,
                ProductInterpreter.FEE_UNCOLLECTED_TEMPLATE,
                mapOf("feeCode" to "MAINT", "charged" to "1.2", "uncollected" to "3.8"),
            ),
        )
        assertThat(ProductStateTransition.apply(state, out, IrFixtures.day).balance.signum()).isZero()
    }

    @Test
    fun `a balance at or below the floor posts nothing and reports the whole fee`() {
        for (balance in listOf("0.00", "-3.00")) {
            val out = interpreter.evaluate(
                savingsV2,
                IrFixtures.state(balance = balance),
                ProductEvent(Hook.SCHEDULED, tag = "FEE_MAINT"),
                clock,
            )
            assertThat(posts(out)).isEmpty()
            assertThat(out.filterIsInstance<Instruction.Notify>().single().variables)
                .containsEntry("charged", "0").containsEntry("uncollected", "5")
        }
    }

    @Test
    fun `a balance that covers the fee above the floor charges it in full and reports nothing`() {
        val event = ProductEvent(Hook.SCHEDULED, tag = "FEE_MAINT")
        val out = interpreter.evaluate(savingsV2, IrFixtures.state(balance = "5.00"), event, clock)
        assertThat(posts(out).single().lines.first().amount).isEqualByComparingTo("5.00")
        assertThat(out.filterIsInstance<Instruction.Notify>()).isEmpty()
    }

    @Test
    fun `under v1 the interpreter ignores every v2 field a model might hold`() {
        val v1 = IrFixtures.savings()
        val smuggled = v1.copy(
            interest = v1.interest!!.copy(
                capitalisationRounding = CapitalisationRounding.DOWN,
                finalResidue = FinalResidue.WRITE_OFF,
            ),
            fees = v1.fees.map { it.copy(floor = BigDecimal.ZERO) },
        )
        val events = listOf(
            IrFixtures.state(balance = "1.20") to ProductEvent(Hook.SCHEDULED, tag = "FEE_MAINT"),
            IrFixtures.state(accrued = "12.345678") to ProductEvent(Hook.SCHEDULED, tag = "CAPITALISATION"),
        )
        for ((state, event) in events) {
            assertThat(interpreter.evaluate(smuggled, state, event, clock))
                .isEqualTo(interpreter.evaluate(v1, state, event, clock))
        }
    }

    // --- cross-version equivalence ---------------------------------------------------------------

    @Test
    fun `a v1 document re-tagged as v2 with no v2 key behaves identically, modulo version and hash`() {
        for (json in listOf(IrFixtures.savingsJson, IrFixtures.termDepositJson)) {
            val v1 = ProductIrParser.parse(json)
            val v2 = ProductIrParser.parse(json.replace("\"irVersion\": 1", "\"irVersion\": 2"))
            assertThat(v2.irVersion).isEqualTo(2)
            assertThat(v2.revisionHash).isNotEqualTo(v1.revisionHash)
            val cases = listOf(
                IrFixtures.state() to ProductEvent(Hook.ON_OPEN),
                IrFixtures.state(balance = "1.20") to ProductEvent(Hook.SCHEDULED, tag = "FEE_MAINT"),
                IrFixtures.state(accrued = "12.345678") to ProductEvent(Hook.SCHEDULED, tag = "CAPITALISATION"),
                IrFixtures.state(accrued = "41.096", openedOn = IrFixtures.day.minusMonths(12)) to
                    ProductEvent(Hook.SCHEDULED, tag = "MATURITY"),
                IrFixtures.state() to ProductEvent(Hook.SCHEDULED, tag = "ACCRUAL"),
            )
            for ((state, event) in cases) {
                val a = interpreter.evaluate(v1, state, event, clock)
                val b = interpreter.evaluate(v2, state, event, clock)
                assertThat(b).allMatch { it.irVersion == 2 && it.revisionHash == v2.revisionHash }
                val mappedBack = InstructionCanonical.write(b)
                    .replace("\"irVersion\":2", "\"irVersion\":1")
                    .replace(v2.revisionHash, v1.revisionHash)
                assertThat(mappedBack).isEqualTo(InstructionCanonical.write(a))
            }
        }
    }

    // --- running state within one evaluation (review of #18646) ----------------------------------

    /** A minimal v2 revision whose scheduled tag `RUN` executes [rules] (JSON action objects) in order. */
    private fun v2Run(
        fees: String,
        rules: List<String>,
        interest: String = INTEREST_DOWN_WRITE_OFF,
        hook: String = "scheduled",
    ): ProductRevisionIr {
        val ruleJson = rules.mapIndexed { i, a ->
            val trigger = if (hook == "scheduled") "\"trigger\": \"RUN\", " else ""
            "{ \"ruleId\": \"run.r$i\", $trigger\"action\": $a }"
        }.joinToString(",")
        val schedule = if (hook == "scheduled") {
            "\"onOpen\": [{ \"ruleId\": \"open.run\", \"action\": { \"type\": \"SCHEDULE\", " +
                "\"hook\": \"scheduled\", \"tag\": \"RUN\", \"cadence\": \"MONTHLY\" } }],"
        } else {
            ""
        }
        return ProductIrParser.parse(
            "{ \"irVersion\": 2, \"productCode\": \"RUN\", \"currency\": \"EUR\", \"interest\": $interest, " +
                "\"fees\": [$fees], \"hooks\": { $schedule \"$hook\": [$ruleJson] } }",
        )
    }

    private fun fee(id: String, amount: String) =
        "{ \"ruleId\": \"$id\", \"feeCode\": \"F\", \"amount\": \"$amount\", \"cadence\": \"MONTHLY\", " +
            "\"accountingClass\": \"FEE_INCOME\", \"floor\": \"0\" }"

    private fun plain(v: BigDecimal) = v.stripTrailingZeros().toPlainString()

    private fun charge(id: String) = "{ \"type\": \"CHARGE_FEE\", \"feeRuleId\": \"$id\" }"

    @Test
    fun `two floored fees in one evaluation cannot together take the deposit below the floor`() {
        val rev = v2Run(fee("fee.a", "80") + "," + fee("fee.b", "80"), listOf(charge("fee.a"), charge("fee.b")))
        val state = IrFixtures.state(balance = "100.00")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.SCHEDULED, tag = "RUN"), clock)
        assertThat(posts(out).map { plain(it.lines.first().amount) }).containsExactly("80", "20")
        assertThat(out.filterIsInstance<Instruction.Notify>().single().variables)
            .containsEntry("charged", "20").containsEntry("uncollected", "60")
        assertThat(ProductStateTransition.apply(state, out, IrFixtures.day).balance.signum()).isZero()
    }

    @Test
    fun `a floored fee after a capitalisation in the same evaluation sees the capitalised balance`() {
        val rev = v2Run(fee("fee.a", "10"), listOf("{ \"type\": \"CAPITALISE_INTEREST\" }", charge("fee.a")))
        val state = IrFixtures.state(balance = "0.00", accrued = "5.00")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.SCHEDULED, tag = "RUN"), clock)
        assertThat(posts(out).map { it.narrative to plain(it.lines.first().amount) })
            .containsExactly("interest capitalisation" to "5", "fee F" to "5")
        assertThat(out.filterIsInstance<Instruction.Notify>().single().variables).containsEntry("uncollected", "5")
    }

    @Test
    fun `an accrual and the final capitalisation on one hook capitalise and write off the running accrued`() {
        val rev = v2Run(
            fees = "",
            rules = listOf("{ \"type\": \"ACCRUE_INTEREST\" }", "{ \"type\": \"CAPITALISE_INTEREST\" }"),
            hook = "onClose",
        )
        // Stub accrual: 3650 x 0.01 / 365 = 0.100000; running accrued 1.004 + 0.1 = 1.104.
        val state = IrFixtures.state(balance = "3650.00", accrued = "1.004")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.ON_CLOSE), clock)
        assertThat(posts(out).map { it.narrative to plain(it.lines.first().amount) }).containsExactly(
            "interest accrual" to "0.1",
            "interest capitalisation" to "1.1",
            "interest residue write-off" to "0.004",
        )
        assertThat(ProductStateTransition.apply(state, out, IrFixtures.day).accruedInterest.signum()).isZero()
    }

    @Test
    fun `a v2 evaluation refuses an account in another currency, v1 keeps its behaviour`() {
        val czk = IrFixtures.state().copy(currency = "CZK")
        assertThatThrownBy { interpreter.evaluate(savingsV2, czk, ProductEvent(Hook.ON_OPEN), clock) }
            .isInstanceOf(ProductEvaluationException::class.java)
            .hasMessageContaining("state currency CZK differs from revision currency EUR")
        assertThat(interpreter.evaluate(IrFixtures.savings(), czk, ProductEvent(Hook.ON_OPEN), clock)).isNotEmpty()
    }

    @Test
    fun `DOWN never posts more than accrued in a 0-digit and a 3-digit currency`() {
        val cases = listOf(
            Triple("JPY", "123.9", "123"),
            Triple("JPY", "0.99", null),
            Triple("BHD", "1.23456", "1.234"),
            Triple("KWD", "0.0009", null),
        )
        for ((ccy, accrued, expected) in cases) {
            val rev = ProductIrParser.parse(savingsV2Json.replace("\"EUR\"", "\"$ccy\""))
            val state = IrFixtures.state(accrued = accrued).copy(currency = ccy)
            val out = interpreter.evaluate(rev, state, ProductEvent(Hook.SCHEDULED, tag = "CAPITALISATION"), clock)
            val posted = posts(out).singleOrNull()?.lines?.first()?.amount
            if (expected == null) assertThat(posted).isNull() else assertThat(posted).isEqualByComparingTo(expected)
            val remainder = accruedAfter(state, out)
            assertThat(remainder.signum()).describedAs("$ccy remainder").isGreaterThanOrEqualTo(0)
            assertThat(posted ?: BigDecimal.ZERO).isLessThanOrEqualTo(BigDecimal(accrued))
        }
    }

    @Test
    fun `the v2 schema and the parser both accept an interest section without the optional v2 keys`() {
        val mapper = ObjectMapper()
        val v2Schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(checkNotNull(javaClass.getResourceAsStream("/product-ir/v2.schema.json")))
        val absent = termV2Json.replace(
            ",\n    \"capitalisationRounding\": \"HALF_UP\",\n    \"finalResidue\": \"WRITE_OFF\"",
            "",
        )
        assertThat(absent).doesNotContain("capitalisationRounding", "finalResidue")
        assertThat(v2Schema.validate(mapper.readTree(absent))).isEmpty()
        assertThat(ProductIrParser.parse(absent).interest!!.finalResidue).isEqualTo(FinalResidue.CARRY)
    }

    // --- running balance: accrual, penalty, posting hooks (re-review of #18646) ------------------

    private fun debit(amount: String) = Posting(EventKind.WITHDRAWAL, PostingDirection.DEBIT, BigDecimal(amount))

    @Test
    fun `an accrual after a capitalisation on one hook accrues on the capitalised balance`() {
        val rev = v2Run("", listOf("{ \"type\": \"CAPITALISE_INTEREST\" }", "{ \"type\": \"ACCRUE_INTEREST\" }"))
        // 36.50 capitalised onto 3650.00; stub accrual 3686.50 x 0.01 / 365 = 0.101 (v1 snapshot: 0.100).
        val state = IrFixtures.state(balance = "3650.00", accrued = "36.50")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.SCHEDULED, tag = "RUN"), clock)
        assertThat(posts(out).map { it.narrative to plain(it.lines.first().amount) })
            .containsExactly("interest capitalisation" to "36.5", "interest accrual" to "0.101")
    }

    @Test
    fun `an early-withdrawal penalty after a fee in one prePosting sees the balance the fee left`() {
        val json = termV2Json
            .replace(
                "\"termDeposit\": {",
                "\"fees\": [${fee("fee.a", "15")}],\n  \"termDeposit\": {",
            )
            .replace(
                "{ \"ruleId\": \"posting.early-withdrawal\",",
                "{ \"ruleId\": \"posting.fee\", \"action\": ${charge("fee.a")} },\n" +
                    "      { \"ruleId\": \"posting.early-withdrawal\",",
            )
        val rev = ProductIrParser.parse(json)
        assertThat(rev.hooks[Hook.PRE_POSTING]!!.map { it.ruleId })
            .containsExactly("posting.fee", "posting.early-withdrawal")
        // 1000 - 980 = 20 projected; the fee takes 15, so the 9.80 penalty would overdraw: rejected.
        val state = IrFixtures.state(balance = "1000.00", openedOn = IrFixtures.day.minusMonths(1))
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.PRE_POSTING, posting = debit("980.00")), clock)
        assertThat(out.map { it::class }).containsExactly(Instruction.Reject::class)
        assertThat((out.single() as Instruction.Reject).reasonCode).isEqualTo("INSUFFICIENT_FUNDS")
        // Without the fee the same withdrawal passes: 20 - 9.80 >= 0.
        val withdrawal = ProductEvent(Hook.PRE_POSTING, posting = debit("980.00"))
        val noFee = interpreter.evaluate(termV2, state, withdrawal, clock)
        assertThat(posts(noFee).single().narrative).isEqualTo("early-withdrawal penalty")
    }

    @Test
    fun `a floored fee on postPosting reads the post-posting balance and does not apply the posting twice`() {
        val rev = v2Run(fee("fee.a", "10"), listOf(charge("fee.a")), hook = "postPosting")
        // postPosting receives the state AFTER the customer posting (ProductReplay, golden runner).
        val state = IrFixtures.state(balance = "4.00")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.POST_POSTING, posting = debit("50.00")), clock)
        assertThat(posts(out).map { plain(it.lines.first().amount) }).containsExactly("4")
        assertThat(out.filterIsInstance<Instruction.Notify>().single().variables).containsEntry("uncollected", "6")
    }

    @Test
    fun `a floored fee on prePosting reads the projected balance`() {
        val rev = v2Run(fee("fee.a", "10"), listOf(charge("fee.a")), hook = "prePosting")
        val state = IrFixtures.state(balance = "50.00")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.PRE_POSTING, posting = debit("46.00")), clock)
        assertThat(posts(out).map { plain(it.lines.first().amount) }).containsExactly("4")
        val afterFee = ProductStateTransition.apply(state, out, IrFixtures.day)
        val applied = ProductStateTransition.applyPosting(afterFee, debit("46.00"), IrFixtures.day)
        assertThat(applied.balance.signum()).isZero()
    }

    @Test
    fun `a forfeiture after an accrual in one prePosting forfeits the running accrued`() {
        val json = termV2Json
            .replace(
                "\"kind\": \"RATE\", \"rate\": \"0.0100\"",
                "\"kind\": \"FORFEITED_INTEREST_FRACTION\", \"fraction\": \"0.5\"",
            )
            .replace(
                "{ \"ruleId\": \"posting.early-withdrawal\",",
                "{ \"ruleId\": \"posting.accrue\", \"action\": { \"type\": \"ACCRUE_INTEREST\" } },\n" +
                    "      { \"ruleId\": \"posting.early-withdrawal\",",
            )
        val rev = ProductIrParser.parse(json)
        assertThat(rev.termDeposit!!.earlyWithdrawal!!.kind).isEqualTo(PenaltyKind.FORFEITED_INTEREST_FRACTION)
        // Stub tiered accrual on 7300.00 (first tier 2 %): 7300 x 0.02 / 365 = 0.400000;
        // running accrued 9.60 + 0.40 = 10.00, half of which is forfeited.
        val state = IrFixtures.state(balance = "7300.00", accrued = "9.60", openedOn = IrFixtures.day.minusMonths(1))
        val withdrawal = ProductEvent(Hook.PRE_POSTING, posting = debit("100.00"))
        val out = interpreter.evaluate(rev, state, withdrawal, clock)
        assertThat(posts(out).map { it.narrative to plain(it.lines.first().amount) }).containsExactly(
            // Accrues on the balance the account holds (7300), not on the projected 7200.
            "interest accrual" to "0.4",
            "forfeited accrued interest" to "5",
        )
    }

    // --- v1 twins: v1 keeps reading the snapshot, so a v1 read of v2-only running state fails here ----

    /** The same document as v1: irVersion 1 and without the v2-only interest keys. */
    private fun asV1(json: String): ProductRevisionIr = ProductIrParser.parse(
        json.replace(Regex("\"irVersion\":\\s*2"), "\"irVersion\": 1")
            .replace(Regex(",\\s*\"capitalisationRounding\":\\s*\"[A-Z_]+\""), "")
            .replace(Regex(",\\s*\"finalResidue\":\\s*\"[A-Z_]+\""), ""),
    ).also { assertThat(it.irVersion).isEqualTo(IrVersion.V1) }

    @Test
    fun `v1 twin - an accrual after a capitalisation on one hook accrues on the state balance`() {
        val v2 = v2Run("", listOf("{ \"type\": \"CAPITALISE_INTEREST\" }", "{ \"type\": \"ACCRUE_INTEREST\" }"))
        val rev = asV1(ProductIrCanonical.canonicalJson(v2))
        val state = IrFixtures.state(balance = "3650.00", accrued = "36.50")
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.SCHEDULED, tag = "RUN"), clock)
        // v1 snapshot: 3650.00 x 0.01 / 365 = 0.100, not the v2 running 0.101.
        assertThat(posts(out).map { it.narrative to plain(it.lines.first().amount) })
            .containsExactly("interest capitalisation" to "36.5", "interest accrual" to "0.1")
    }

    @Test
    fun `v1 twin - a forfeiture after an accrual in one prePosting forfeits the state accrued`() {
        val json = termV2Json
            .replace(
                "\"kind\": \"RATE\", \"rate\": \"0.0100\"",
                "\"kind\": \"FORFEITED_INTEREST_FRACTION\", \"fraction\": \"0.5\"",
            )
            .replace(
                "{ \"ruleId\": \"posting.early-withdrawal\",",
                "{ \"ruleId\": \"posting.accrue\", \"action\": { \"type\": \"ACCRUE_INTEREST\" } },\n" +
                    "      { \"ruleId\": \"posting.early-withdrawal\",",
            )
        val rev = asV1(json)
        val state = IrFixtures.state(balance = "7300.00", accrued = "9.60", openedOn = IrFixtures.day.minusMonths(1))
        val out = interpreter.evaluate(rev, state, ProductEvent(Hook.PRE_POSTING, posting = debit("100.00")), clock)
        // v1 snapshot: half of the state's 9.60, not of the v2 running 10.00.
        assertThat(posts(out).map { it.narrative to plain(it.lines.first().amount) }).containsExactly(
            "interest accrual" to "0.4",
            "forfeited accrued interest" to "4.8",
        )
    }

    private companion object {
        const val INTEREST_DOWN_WRITE_OFF =
            "{ \"ruleId\": \"interest.base\", \"rateType\": \"FIXED\", \"rate\": \"0.01\", " +
                "\"dayCount\": \"ACT_365_FIXED\", \"accrualCadence\": \"DAILY\", " +
                "\"capitalisationCadence\": \"MONTHLY\", " +
                "\"accrualRounding\": \"INTEREST_ACCRUAL\", \"postingRounding\": \"LEDGER_POSTING\", " +
                "\"capitalisationRounding\": \"DOWN\", \"finalResidue\": \"WRITE_OFF\" }"
        const val SAVINGS_V2_HASH = "44e641005241e14f7c62bf1507833e5d772fed661df39825aba7d3615ffcebd6"
        const val TERM_DEPOSIT_V2_HASH = "b870508e2032cf538b2f8f4f436ba03e3bb0008b69a8cda5a169cad627dc38f9"
    }
}
