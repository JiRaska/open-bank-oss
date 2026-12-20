// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionNotFoundException
import com.openbank.account.application.port.out.CatalogRevisionUnavailableException
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.application.usecase.IrOpeningDecider
import com.openbank.account.application.usecase.IrOpeningOutcome
import com.openbank.account.application.usecase.IrOpeningRefusal
import com.openbank.account.application.usecase.IrOpeningVerdict
import com.openbank.account.application.usecase.OpeningShadowComparator
import com.openbank.account.application.usecase.OpeningShadowResult
import com.openbank.account.application.usecase.ProductIrOpeningDecision
import com.openbank.account.application.usecase.registerOpeningDecisionMetrics
import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.ConsumerIrSignatureVerifier
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.LocalMlDsaIrSigner
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * `decision-mode: ir` for openings (ADR-0352 §9). Negative cases first: every way the IR cannot decide must
 * refuse with its own reason and never read as an allowed opening.
 */
class IrOpeningDeciderTest {

    private val registry = SimpleMeterRegistry()
    private val realCompare = OpeningShadowComparator(ProductInterpreter(FinanceProductArithmetic))::compare

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        override suspend fun find(revisionId: String): StoredRevisionIr? = rows[revisionId]

        /** This many writes fail before the store works. */
        var failStores = 0
        override suspend fun store(copy: StoredRevisionIr): StoredRevisionIr {
            if (failStores-- > 0) error("database down")
            return rows.getOrPut(copy.revisionId) { copy }
        }
        override suspend fun firstDualRevisionNumber(productCode: String) =
            rows.values.filter { it.mlDsa != null && it.identity?.productCode == productCode }
                .minOfOrNull { it.identity!!.revisionNumber }
    }

    private fun decider(
        fetch: (String) -> StoredRevisionIr = { ShadowFixtures.signed(it) },
        verifier: IrSignatureVerifierPort? = ShadowFixtures.signer,
        copies: Copies = Copies(),
        compare: (ProductRevisionIr, ShadowLegacyOpening) -> List<OpeningShadowResult> = realCompare,
    ) = IrOpeningDecider(
        copies,
        object : CatalogRevisionIrPort {
            override suspend fun fetch(revisionId: String) = fetch(revisionId)
        },
        verifier,
        compare,
        registry,
    )

    private fun decide(d: IrOpeningDecider, opening: ShadowLegacyOpening = ShadowFixtures.opening()) =
        runBlocking { d.decide(opening) }

    private fun count(name: String, vararg tags: String) = registry.find(name).tags(*tags).counter()?.count() ?: 0.0

    @Test
    fun `an unverified signature refuses the opening`() {
        val wrongKey = HmacIrSigner("another-secret-of-sufficient-length".toByteArray(), "product-ir-publish")
        val copies = Copies()
        assertThat(decide(decider(verifier = wrongKey, copies = copies)))
            .isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.VERIFICATION_FAILED))
        assertThat(copies.rows).describedAs("an unverified copy is never stored").isEmpty()
        assertThat(count(IrOpeningDecider.REFUSED, "reason", "VERIFICATION_FAILED")).isEqualTo(1.0)
    }

    @Test
    fun `verification disabled refuses every opening`() {
        assertThat(decide(decider(verifier = null)))
            .isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.VERIFICATION_DISABLED))
    }

    @Test
    fun `an unsupported fact refuses the opening`() {
        // The comparator answers Unmapped for a fact the opening state does not carry (here: another currency).
        val outcome = decide(decider(), ShadowFixtures.opening(currency = "CZK"))
        assertThat(outcome).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.FACT_UNSUPPORTED))
        assertThat(outcome!!.verdict).isNotEqualTo(IrOpeningVerdict.ALLOWED)
    }

    @Test
    fun `a pin without IR refuses, never decides on legacy`() {
        assertThat(decide(decider(), ShadowFixtures.opening(irHash = null)))
            .isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.NO_IR))
    }

    @Test
    fun `a copy that is not the pinned revision refuses`() {
        val other = UUID.randomUUID().toString()
        assertThat(decide(decider(fetch = { ShadowFixtures.signed(other) })))
            .isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.PIN_MISMATCH))
    }

    @Test
    fun `catalog outcomes refuse with their own retryability`() {
        val unavailable = decide(decider(fetch = { throw CatalogRevisionUnavailableException("down") }))
        assertThat(unavailable).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.REVISION_UNAVAILABLE))
        assertThat(IrOpeningRefusal.REVISION_UNAVAILABLE.retry).isTrue()
        val missing = decide(decider(fetch = { throw CatalogRevisionNotFoundException("gone") }))
        assertThat(missing).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.REVISION_NOT_FOUND))
        assertThat(IrOpeningRefusal.REVISION_NOT_FOUND.retry).isFalse()
    }

    @Test
    fun `an evaluation fault refuses the opening`() {
        val outcome = decide(decider(compare = { _, _ -> throw ProductEvaluationException("boom") }))
        assertThat(outcome).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.IR_EVALUATION_FAILED))
    }

    @Test
    fun `an onOpen reject rejects the opening`() {
        val outcome = decide(
            decider(compare = { _, _ -> listOf(OpeningShadowResult.Compared("open.kyc", true, "KYC_INCOMPLETE")) }),
        )
        assertThat(outcome).isEqualTo(IrOpeningOutcome.Rejected("open.kyc", "KYC_INCOMPLETE"))
        assertThat(count(IrOpeningDecider.DECISIONS, "outcome", "REJECTED")).isEqualTo(1.0)
    }

    @Test
    fun `an empty onOpen hook is its own verdict, not ALLOWED`() {
        val outcome = decide(decider(compare = { _, _ -> emptyList() }))
        assertThat(outcome!!.verdict).isEqualTo(IrOpeningVerdict.NO_ONOPEN_RULES)
        assertThat(count(IrOpeningDecider.DECISIONS, "outcome", "ALLOWED")).isZero()
    }

    @Test
    fun `the signed reference product allows the opening and stores the verified copy`() {
        val copies = Copies()
        val outcome = decide(decider(copies = copies))
        assertThat(outcome).isInstanceOf(IrOpeningOutcome.Allowed::class.java)
        assertThat((outcome as IrOpeningOutcome.Allowed).ruleIds).isNotEmpty()
        assertThat(copies.rows).hasSize(1)
        assertThat(count(IrOpeningDecider.DECISIONS, "outcome", "ALLOWED")).isEqualTo(1.0)
    }

    @Test
    fun `every decision and refusal series is registered at zero before the first opening`() {
        registerOpeningDecisionMetrics(registry)
        IrOpeningVerdict.entries.forEach {
            assertThat(registry.find(IrOpeningDecider.DECISIONS).tags("outcome", it.name).counter()).isNotNull
        }
        IrOpeningRefusal.entries.forEach {
            assertThat(registry.find(IrOpeningDecider.REFUSED).tags("reason", it.name).counter()?.count()).isZero()
        }
    }

    @Test
    fun `shadow mode leaves the legacy path deciding`() {
        assertThat(runBlocking { ProductIrOpeningDecision.LegacyDecides.decide(ShadowFixtures.opening()) }).isNull()
    }

    /** ADR-0403 D5: the opening decision path seeds the cutover from the store too, not only the shadow. */
    @Test
    fun `a later legacy-key revision is refused once the store holds a dual revision of the product`() {
        val legacy = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "legacy")
        val mlDsa = LocalMlDsaIrSigner("ml-dsa")
        val base = ShadowFixtures.opening()
        val opening = base.copy(pin = base.pin.copy(revisionNumber = 2))
        val copies = Copies()
        fun decide(): IrOpeningOutcome? = runBlocking {
            val fetch = { id: String ->
                val stored = ShadowFixtures.signed(id)
                val identity = stored.identity!!.copy(revisionNumber = 2)
                stored.copy(identity = identity, signature = legacy.sign(identity))
            }
            val verifier =
                ConsumerIrSignatureVerifier(mapOf("legacy" to legacy), emptyMap(), emptySet(), setOf("legacy"))
            decider(fetch, verifier, copies).decide(opening)
        }
        assertThat(decide()).isInstanceOf(IrOpeningOutcome.Allowed::class.java)
        copies.rows.clear()
        val dual = ShadowFixtures.signed("00000000-0000-0000-0000-0000000000d1")
        copies.rows[dual.revisionId] = dual.copy(mlDsa = mlDsa.signMlDsa(dual.identity!!))
        assertThat(decide()).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.VERIFICATION_FAILED))
    }

    @Test
    fun `after a failed write, a different second answer is verified itself and never stored`() {
        val opening = ShadowFixtures.opening()
        val good = ShadowFixtures.signed(opening.pin.revisionId.toString())
        val forger = HmacIrSigner("another-secret-of-sufficient-length".toByteArray(), good.signature!!.keyId)
        val answers = ArrayDeque(listOf(good, good.copy(signature = forger.sign(good.identity!!)), good))
        val copies = Copies().apply { failStores = 1 }
        val decider = decider({ answers.removeFirst() }, copies = copies)
        assertThat(decide(decider, opening)).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.RESOLUTION_FAILED))
        assertThat(decide(decider, opening)).isEqualTo(IrOpeningOutcome.Refused(IrOpeningRefusal.VERIFICATION_FAILED))
        assertThat(copies.rows).describedAs("an unverified copy is never stored").isEmpty()
        assertThat(decide(decider, opening)).isInstanceOf(IrOpeningOutcome.Allowed::class.java)
        assertThat(copies.rows.values).containsExactly(good)
    }
}
