// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.shadow

import com.openbank.billing.application.port.out.CatalogRevisionIrPort
import com.openbank.billing.application.port.out.CatalogRevisionUnavailableException
import com.openbank.billing.application.port.out.RevisionIrCopyPort
import com.openbank.billing.application.port.out.StoredRevisionIr
import com.openbank.billing.application.usecase.FeeShadowComparator
import com.openbank.billing.application.usecase.IrFeeDecider
import com.openbank.billing.application.usecase.IrFeeOutcome
import com.openbank.billing.application.usecase.VerifiedRevisionResolver
import com.openbank.billing.domain.ShadowLegacyFee
import com.openbank.billing.infrastructure.adapter.RestCatalogRevisionIrPort
import com.openbank.billing.infrastructure.shadow.IrVerificationMode
import com.openbank.billing.infrastructure.shadow.ProductIrDecisionMode
import com.openbank.billing.infrastructure.shadow.ProductIrModeGuard
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.security.FieldProtectionException
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * ADR-0352 §9 phase 3 switch: the IR as billing's only decision path. The IR decides from the signed
 * revision and the frozen facts alone; wherever it cannot decide it refuses with a reason — the legacy
 * decision it is handed is never echoed back.
 */
class IrFeeDeciderTest {

    private val signer = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "product-ir-publish")
    private val hash = ProductIrParser.parse(ShadowFixtures.IR).revisionHash

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        override suspend fun find(revisionId: String) = rows[revisionId]
        override suspend fun store(copy: StoredRevisionIr) = rows.getOrPut(copy.revisionId) { copy }
    }

    private fun signed(revisionId: String, signature: IrSignature = signer.sign(ShadowFixtures.pin(revisionId))) =
        StoredRevisionIr(revisionId, true, hash, ShadowFixtures.IR, signature, ShadowFixtures.identity(revisionId))

    private fun decider(fetch: (String) -> StoredRevisionIr, verifier: IrSignatureVerifierPort? = signer) =
        IrFeeDecider(
            VerifiedRevisionResolver(
                Copies(),
                object : CatalogRevisionIrPort {
                    override suspend fun fetch(revisionId: String) = fetch(revisionId)
                },
                verifier,
            ),
            FeeShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        )

    @Test
    fun `the IR decides each fee from the facts, not from the legacy decision it is handed`(): Unit = runBlocking {
        // Legacy says waived at 500 (wrong); the IR charges 4.90 below the 1 000 threshold.
        val below = decider({ signed(it) }).decide(ShadowFixtures.input("500.00", listOf(ShadowFixtures.waived())))
        below as IrFeeOutcome.Decided
        assertThat(below.productCode).isEqualTo("CA-TEST")
        assertThat(below.charges.keys).containsExactly("MAINT")
        assertThat(below.charges.getValue("MAINT")).isEqualByComparingTo("4.90")
        // Legacy says charged at 5 000 (wrong); the IR waives at or above the threshold.
        val above = decider({ signed(it) }).decide(ShadowFixtures.input("5000.00", listOf(ShadowFixtures.charged())))
        val charges = (above as IrFeeOutcome.Decided).charges
        assertThat(charges.getValue("MAINT").signum()).isZero()
    }

    @Test
    fun `a monthly fee beside a monthly capitalisation is decided, not refused`(): Unit = runBlocking {
        val json = ShadowFixtures.IR
            .replace(
                "\"fees\":",
                """"interest":{"ruleId":"interest.base","rateType":"FIXED","rate":"0.01","dayCount":"ACT_365_FIXED",
                "accrualCadence":"DAILY","capitalisationCadence":"MONTHLY","accrualRounding":"INTEREST_ACCRUAL",
                "postingRounding":"LEDGER_POSTING"},"fees":""",
            )
            .replace(
                "\"onOpen\":[",
                """"onOpen":[{"ruleId":"open.cap","action":{"type":"SCHEDULE","hook":"scheduled","tag":"CAP",
                "cadence":"MONTHLY"}},""",
            )
            .replace(
                "\"scheduled\":[",
                """"scheduled":[{"ruleId":"scheduled.cap","trigger":"CAP","action":{"type":"CAPITALISE_INTEREST"}},""",
            )
        fun revision(id: String) = StoredRevisionIr(
            id,
            true,
            ProductIrParser.parse(json).revisionHash,
            json,
            signer.sign(ShadowFixtures.pin(id, json)),
            ShadowFixtures.identity(id, json),
        )
        val base = ShadowFixtures.input("500.00", listOf(ShadowFixtures.waived()))
        val input = base.copy(
            expectedRevision = ShadowFixtures.identity(base.productRevisionId, json),
            scheduledTrigger = null,
        )
        val decided = decider(::revision).decide(input)
        assertThat((decided as IrFeeOutcome.Decided).charges.getValue("MAINT")).isEqualByComparingTo("4.90")
    }

    @Test
    fun `verification off, an unavailable catalog, or a bad signature refuse and never decide`(): Unit = runBlocking {
        val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
        assertThat(decider({ signed(it) }, verifier = null).decide(input))
            .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_VERIFICATION_DISABLED"))
        assertThat(
            decider({
                throw CatalogRevisionUnavailableException("down", IllegalStateException("down"))
            }).decide(input),
        )
            .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_REVISION_UNAVAILABLE", retry = true))
        val forged = HmacIrSigner("another-secret-of-sufficient-length-xx".toByteArray(), "product-ir-publish")
        assertThat(decider({ signed(it, forged.sign(ShadowFixtures.pin(it))) }).decide(input))
            .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_VERIFICATION_FAILED"))
    }

    @Test
    fun `an unknown required fact or a fee the IR does not know refuses the whole assessment`(): Unit = runBlocking {
        assertThat(decider({ signed(it) }).decide(ShadowFixtures.input(null, listOf(ShadowFixtures.charged()))))
            .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_INPUT_UNKNOWN"))
        val unknownFee = ShadowLegacyFee("OTHER", BigDecimal("2.00"), waived = false)
        val mixed = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged(), unknownFee))
        assertThat(decider({ signed(it) }).decide(mixed)).isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_RULE_UNMAPPED"))
    }

    @Test
    fun `a no-IR catalog answer for an IR-pinned revision is a retried verification failure, never NO_IR`(): Unit =
        runBlocking {
            val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
            // The real catalog shape for a revision without behaviour: no identity at all.
            val real = RestCatalogRevisionIrPort(mockk())
                .parse(input.productRevisionId, """{"id":"${input.productRevisionId}","content":{}}""")
            assertThat(real.hasIr).isFalse()
            assertThat(decider({ real }).decide(input))
                .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_VERIFICATION_FAILED", retry = true))
        }

    @Test
    fun `an account pinned to an unmigrated revision is a final NO_IR, an unreadable IR identity is not`(): Unit =
        runBlocking {
            val base = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
            assertThat(
                decider({
                    RestCatalogRevisionIrPort(mockk()).parse(it, """{"id":"$it","content":{}}""")
                }).decide(ShadowFixtures.unmigrated(base)),
            )
                .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_NO_IR"))
            // No identity frozen but the terms did carry IR (unreadable identity): not a final NO_IR.
            assertThat(decider({ signed(it) }).decide(base.copy(expectedRevision = null)))
                .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_INPUT_UNKNOWN"))
        }

    @Test
    fun `a manual post with no cadence cannot say which schedule fired and refuses`(): Unit = runBlocking {
        val manual = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
            .copy(scheduledCadence = null, scheduledTrigger = null)
        assertThat(decider({ signed(it) }).decide(manual)).isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_INPUT_UNKNOWN"))
    }

    @Test
    fun `a failed verifier login refuses the fee and is retried, never decided on another path`(): Unit = runBlocking {
        val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
        val loginFails = IrSignatureVerifierPort { _, _ -> throw FieldProtectionException("login refused") }
        assertThat(decider({ signed(it) }, loginFails).decide(input))
            .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_VERIFIER_UNAVAILABLE", retry = true))
    }

    @Test
    fun `a fault while resolving the revision is a named refusal, not an escape`(): Unit = runBlocking {
        val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
        assertThat(decider({ throw IllegalStateException("db blip") }).decide(input))
            .isEqualTo(IrFeeOutcome.Refused("PRODUCT_IR_RESOLUTION_FAILED", retry = true))
    }

    @Test
    fun `ir with verification disabled, or an unknown decision mode, fails the boot`() {
        assertThatThrownBy { ProductIrModeGuard(IrVerificationMode.DISABLED, ProductIrDecisionMode.IR) }
            .hasMessageContaining("decision-mode=ir needs")
        assertThatThrownBy { ProductIrModeGuard(IrVerificationMode.DISABLED, "legacy") }
            .hasMessageContaining("must be one of")
        ProductIrModeGuard(IrVerificationMode.DISABLED, ProductIrDecisionMode.SHADOW)
        ProductIrModeGuard(IrVerificationMode.OPENBAO, ProductIrDecisionMode.IR)
    }
}
