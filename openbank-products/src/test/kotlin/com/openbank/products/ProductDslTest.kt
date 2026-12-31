// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products

import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.WaiveOperator
import com.openbank.libs.product.ir.Cadence
import com.openbank.libs.product.ir.CapitalisationRounding
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.FinalResidue
import com.openbank.libs.product.ir.IrVersion
import com.openbank.libs.product.ir.MaturityAction
import com.openbank.libs.product.ir.PostingAttribute
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.RateType
import com.openbank.libs.product.ir.RepaymentComponent
import com.openbank.libs.testing.product.GoldenScenario
import com.openbank.products.catalog.ReferenceProducts
import com.openbank.products.dsl.anyOf
import com.openbank.products.dsl.comparison
import com.openbank.products.dsl.countEvents
import com.openbank.products.dsl.not
import com.openbank.products.dsl.postingComparison
import com.openbank.products.dsl.product
import com.openbank.products.dsl.sumEvents
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** The DSL writes the document verbatim and validates nothing itself: the parser is the one validator. */
class ProductDslTest {

    @Test
    fun `tiers make a TIERED rate and a forfeited-interest penalty lands as declared`() {
        val p = product("t", "T-1", "CZK") {
            interest("interest.base") {
                tier("0.00", "1000.00", "0.0100")
                tier("1000.00", null, "0.0200")
                capitalisationCadence = Cadence.AT_MATURITY
            }
            termDeposit("term.main", 6, MaturityAction.PAY_OUT) { forfeitedInterest("term.forfeit", "0.5000") }
            onOpen {
                schedule("open.accrual", "ACCRUAL", Cadence.DAILY)
                schedule("open.maturity", "MATURITY", Cadence.AT_MATURITY)
            }
            scheduled {
                accrueInterest("s.accrue", "ACCRUAL")
                mature("s.mature", "MATURITY")
            }
            prePosting { earlyWithdrawalPenalty("p.penalty") }
        }
        val rev = p.compile()
        assertThat(rev.interest!!.rateType).isEqualTo(RateType.TIERED)
        assertThat(rev.interest!!.tiers).hasSize(2)
        assertThat(rev.termDeposit!!.earlyWithdrawal!!.fraction!!.toPlainString()).isEqualTo("0.5000")
        assertThat(p.sources).containsKeys("interest.base", "term.main", "term.forfeit", "open.accrual", "p.penalty")
    }

    @Test
    fun `predicate helpers produce the closed-language trees the parser reads`() {
        val pred = anyOf(
            not(countEvents(EventKind.CARD_PAYMENT, 30, WaiveOperator.GTE, 3)),
            sumEvents(EventKind.DEPOSIT, 90, WaiveOperator.GT, "1000.00"),
            comparison(WaiveAttribute.SEGMENT, WaiveOperator.EQ, textValue = "PREMIUM"),
        )
        assertThat(pred.tree["type"]).isEqualTo("or")

        @Suppress("UNCHECKED_CAST")
        val operands = pred.tree["operands"] as List<Map<String, Any?>>
        assertThat(operands.map { it["type"] }).containsExactly("not", "sumEvents", "comparison")
        assertThat(operands[2]).doesNotContainKey("threshold")
        val p = product("w", "W-1", "EUR") {
            fee("fee.card", "CARD", "1.00", Cadence.MONTHLY, waiver = pred)
            onOpen { schedule("open.fee", "FEE", Cadence.MONTHLY) }
            scheduled { chargeFee("s.fee", "FEE", "fee.card") }
            prePosting {
                reject(
                    "p.reject",
                    postingComparison(PostingAttribute.POSTING_AMOUNT, WaiveOperator.GT, "10000.00"),
                    "LIMIT",
                )
            }
        }
        assertThat(p.compile().fees.single().waiver).isNotNull()
    }

    @Test
    fun `an invalid document is refused by the parser with the path of every problem`() {
        val p = product("bad", "BAD-1", "EUR") {
            interest("interest.base") { rate = "0.0250" }
            scheduled { chargeFee("s.fee", "FEE", feeRuleId = "fee.does-not-exist") }
        }
        assertThatThrownBy { p.compile() }
            .isInstanceOf(ProductIrValidationException::class.java)
            .hasMessageContaining("fee.does-not-exist")
    }

    // --- IR v2 (#14210) -----------------------------------------------------------------------------

    private fun libsGoldenRevision(name: String) = GoldenScenario.parse(
        checkNotNull(javaClass.getResourceAsStream("/product-golden/$name.json")) { "missing $name" }
            .readBytes().toString(Charsets.UTF_8),
    ).revision

    @Test
    fun `a v2 DSL product compiles to the libs canonical form of the same document`() {
        val pairs = listOf(
            ReferenceProducts.savingsV2Capitalisation to "v2-capitalisation-down-and-final-residue",
            ReferenceProducts.savingsV2FeeFloor to "v2-fee-floor-dormant-account",
        )
        for ((dsl, golden) in pairs) {
            val expected = libsGoldenRevision(golden)
            val compiled = dsl.compile()
            assertThat(compiled.irVersion).isEqualTo(IrVersion.V2)
            assertThat(compiled.revisionHash).describedAs(dsl.name).isEqualTo(expected.revisionHash)
            assertThat(dsl.canonicalJson()).isEqualTo(ProductIrCanonical.canonicalJson(expected))
            // The artifact round-trips through the one parser to the same hash.
            assertThat(ProductIrParser.parse(dsl.canonicalJson()).revisionHash).isEqualTo(expected.revisionHash)
        }
        val cap = ReferenceProducts.savingsV2Capitalisation.compile().interest!!
        assertThat(cap.capitalisationRounding).isEqualTo(CapitalisationRounding.DOWN)
        assertThat(cap.finalResidue).isEqualTo(FinalResidue.WRITE_OFF)
        assertThat(ReferenceProducts.savingsV2FeeFloor.compile().fees.single().floor).isEqualByComparingTo("0")
    }

    @Test
    fun `a loan repayment order lands as declared`() {
        val rev = product("loan", "LOAN-1", "EUR", irVersion = IrVersion.V2) {
            repayment("repayment.order", RepaymentComponent.INTEREST, RepaymentComponent.PRINCIPAL)
            prePosting { allocateRepayment("pre.allocate") }
        }.compile()
        assertThat(rev.repayment!!.allocationOrder)
            .containsExactly(RepaymentComponent.INTEREST, RepaymentComponent.PRINCIPAL)
    }

    @Test
    fun `an unset v2 construct is absent from the tree, and v2 canonicalises the absent interest keys to defaults`() {
        fun build(version: Int) = product("p", "P-1", "EUR", irVersion = version) {
            interest("interest.base") { rate = "0.0250" }
            fee("fee.x", feeCode = "X", amount = "1.00", cadence = Cadence.MONTHLY)
        }
        val v1 = build(IrVersion.V1)
        assertThat(v1.tree["irVersion"]).isEqualTo(IrVersion.V1)
        @Suppress("UNCHECKED_CAST")
        val interest = v1.tree["interest"] as Map<String, Any?>
        assertThat(interest).doesNotContainKeys("capitalisationRounding", "finalResidue")
        @Suppress("UNCHECKED_CAST")
        assertThat((v1.tree["fees"] as List<Map<String, Any?>>).single()).doesNotContainKey("floor")
        assertThat(v1.canonicalJson()).doesNotContain("capitalisationRounding", "finalResidue", "\"floor\"")

        val v2 = build(IrVersion.V2).canonicalJson()
        assertThat(v2).contains("\"capitalisationRounding\":\"HALF_UP\"", "\"finalResidue\":\"CARRY\"")
        val explicit = product("p", "P-1", "EUR", irVersion = IrVersion.V2) {
            interest("interest.base") {
                rate = "0.0250"
                capitalisationRounding = CapitalisationRounding.HALF_UP
                finalResidue = FinalResidue.CARRY
            }
            fee("fee.x", feeCode = "X", amount = "1.00", cadence = Cadence.MONTHLY)
        }
        // An absent key and its default are one revision with one hash.
        assertThat(explicit.canonicalJson()).isEqualTo(v2)
    }

    @Test
    fun `a v2 construct under irVersion 1 is rejected by the parser as an unknown key`() {
        val cases = listOf(
            "capitalisationRounding" to product("p", "P-1", "EUR") {
                interest("interest.base") {
                    rate = "0.0250"
                    capitalisationRounding = CapitalisationRounding.DOWN
                }
            },
            "finalResidue" to product("p", "P-1", "EUR") {
                interest("interest.base") {
                    rate = "0.0250"
                    finalResidue = FinalResidue.WRITE_OFF
                }
            },
            "floor" to product("p", "P-1", "EUR") {
                fee("fee.x", feeCode = "X", amount = "1.00", cadence = Cadence.MONTHLY, floor = "0.00")
            },
        )
        for ((key, p) in cases) {
            assertThatThrownBy { p.compile() }
                .describedAs(key)
                .isInstanceOf(ProductIrValidationException::class.java)
                .hasMessageContaining("$key: unknown key")
        }
        // Control: the same document under irVersion 2 is valid, so the rejection is about the version.
        assertThat(
            product("p", "P-1", "EUR", irVersion = IrVersion.V2) {
                fee("fee.x", feeCode = "X", amount = "1.00", cadence = Cadence.MONTHLY, floor = "0.00")
            }.compile().fees.single().floor,
        ).isEqualByComparingTo("0")
    }

    @Test
    fun `an unsupported irVersion is refused`() {
        val p = product("p", "P-1", "EUR", irVersion = 3) {
            fee("fee.x", feeCode = "X", amount = "1.00", cadence = Cadence.MONTHLY)
        }
        assertThatThrownBy { p.compile() }.hasMessageContaining("unsupported irVersion 3")
    }
}
