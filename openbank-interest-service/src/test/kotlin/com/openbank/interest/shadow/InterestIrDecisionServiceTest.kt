// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.shadow

import com.openbank.interest.application.port.out.CatalogRevisionIrPort
import com.openbank.interest.application.port.out.PinnedRevisionRef
import com.openbank.interest.application.port.out.PinnedRevisionRefPort
import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.application.port.out.RevisionIrCopyPort
import com.openbank.interest.application.port.out.RevisionUse
import com.openbank.interest.application.port.out.StoredRevisionIr
import com.openbank.interest.application.usecase.InterestIrDecider
import com.openbank.interest.application.usecase.InterestIrDecisionService
import com.openbank.interest.application.usecase.InterestShadowComparator
import com.openbank.interest.application.usecase.VerifiedRevisionResolver
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.DayCount
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0352 §9 phase 3 switch for interest: the pinned revision's verified IR decides the accrual and the
 * capitalised gross, read from a preload made off the posting path. What the IR does not govern stays
 * legacy (null); what it governs and cannot decide refuses — it is never answered with a legacy amount.
 */
class InterestIrDecisionServiceTest {

    private val revisionId = UUID.randomUUID()
    private val configId = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val comparator = InterestShadowComparator(ProductInterpreter(FinanceProductArithmetic))

    private class Pins(var ref: PinnedRevisionRef?, val others: List<PinnedRevisionRef> = emptyList()) :
        PinnedRevisionRefPort {
        override fun find(accountId: UUID, productId: String, currency: String): Uni<PinnedRevisionRef?> =
            Uni.createFrom().item(ref)

        var firstUse: List<PinnedRevisionRef> = emptyList()

        override suspend fun pinnedRevisions(limit: Int) = others + listOfNotNull(ref)

        override suspend fun firstUseRevisions(limit: Int, on: LocalDate) = firstUse
    }

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        override suspend fun find(revisionId: String) = rows[revisionId]
        override suspend fun store(copy: StoredRevisionIr) = rows.getOrPut(copy.revisionId) { copy }
        override suspend fun firstDualRevisionNumber(productCode: String) =
            rows.values.filter { it.mlDsa != null && it.identity?.productCode == productCode }
                .minOfOrNull { it.identity!!.revisionNumber }
    }

    private fun signed(id: String): StoredRevisionIr = signed(id, ShadowFixtures.SAVINGS_CZK)

    private fun signed(id: String, ir: String): StoredRevisionIr {
        val identity = ShadowFixtures.identity(id, ir)
        return StoredRevisionIr(
            id,
            true,
            identity.revisionHash,
            ir,
            ShadowFixtures.signer.sign(identity),
            identity = identity,
            contentHash = ShadowFixtures.CONTENT_HASH,
        )
    }

    private val meters = SimpleMeterRegistry()
    private val preloadedAt = Instant.parse("2027-01-02T01:05:00Z")

    private fun service(
        pins: Pins,
        verifier: IrSignatureVerifierPort? = ShadowFixtures.signer,
        fetch: (String) -> StoredRevisionIr = ::signed,
    ) = InterestIrDecisionService(
        pins,
        VerifiedRevisionResolver(
            Copies(),
            object : CatalogRevisionIrPort {
                override suspend fun fetch(revisionId: String) = fetch(revisionId)
            },
            verifier,
        ),
        InterestIrDecider(comparator),
        Clock.fixed(preloadedAt, ZoneOffset.UTC),
        meters,
    )

    private fun pinned(
        hash: String = ShadowFixtures.CONTENT_HASH,
        config: UUID? = configId,
        product: String? = "savings",
        currency: String? = "CZK",
        rate: String? = "0.030000000000000000",
        dayCount: DayCount? = DayCount.ACT_365,
    ) = Pins(PinnedRevisionRef(revisionId, hash, config, product, currency, rate?.let(::BigDecimal), dayCount))

    /** Another revision pinned under the reference product's own terms. */
    private fun sameTerms(id: UUID, config: UUID) = pinned(config = config).ref!!.copy(revisionId = id)

    private fun preloadRefusals(reason: String) =
        meters.find(InterestIrDecisionService.PRELOAD_REFUSED).tag("reason", reason).counter()?.count() ?: 0.0

    private val request = AccrualRequest(account, "savings", BigDecimal("100000.00"), "CZK", LocalDate.of(2028, 2, 29))

    private fun accrual(svc: InterestIrDecisionService, config: UUID = configId) =
        svc.accrualAmount(request, config).await().indefinitely()

    @Test
    fun `a pinned accrual is decided by the preloaded IR, at the reference product's rate`(): Unit = runBlocking {
        val svc = service(pinned())
        assertThat(svc.preload(request.accrualDate)).isEqualTo(1)
        // Independent of the code under test: savings-czk is FIXED 3 % p.a., ACT/365 FIXED. Like the legacy path,
        // the daily rate is rounded to scale 10 first (0.03 / 365 = 0.0000821918), then balance x rate at scale 6:
        // 100000.00 x 0.0000821918 = 8.219180 (not 8.219178, which an unrounded rate would give).
        val dailyRate = BigDecimal("0.03").divide(BigDecimal(365), 10, RoundingMode.HALF_UP)
        val expected = BigDecimal("100000.00").multiply(dailyRate).setScale(6, RoundingMode.HALF_UP)
        assertThat(expected).isEqualByComparingTo("8.219180")
        assertThat(accrual(svc)).isEqualByComparingTo(expected)
    }

    @Test
    fun `an undecidable revision is preflighted not eligible, counted by construct, refused deterministically`(): Unit =
        runBlocking {
            // The snapshot is EUR, the signed IR is CZK: structurally undecidable, every time.
            val svc = service(pinned(currency = "EUR"))
            assertThat(svc.preload(request.accrualDate)).isZero()
            assertThat(svc.ineligibleReason(revisionId)).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:currency")
            assertThat(preloadRefusals("PRODUCT_IR_RULE_UNMAPPED:currency")).isEqualTo(1.0)
            // Settled: a second preload neither re-probes nor re-counts.
            svc.preload(request.accrualDate)
            assertThat(preloadRefusals("PRODUCT_IR_RULE_UNMAPPED:currency")).isEqualTo(1.0)
            assertThatThrownBy { accrual(svc) }
                .isInstanceOfSatisfying(ProductIrDecisionRefusedException::class.java) {
                    assertThat(it.deterministic).isTrue()
                    assertThat(it.reason).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:currency")
                }
        }

    @Test
    fun `one revision failing to preload is counted and does not stop the others`(): Unit = runBlocking {
        val broken =
            sameTerms(UUID.randomUUID(), UUID.randomUUID())
        val svc =
            service(
                Pins(
                    sameTerms(revisionId, configId),
                    listOf(broken),
                ),
            ) {
                if (it == broken.revisionId.toString()) error("catalog exploded") else signed(it)
            }
        assertThat(svc.preload(request.accrualDate)).isEqualTo(1)
        assertThat(preloadRefusals(InterestIrDecisionService.PRELOAD_ERROR)).isEqualTo(1.0)
        assertThat(accrual(svc)).isNotNull()
    }

    @Test
    fun `a revision whose config was cached for another product refuses as an identity mismatch`(): Unit = runBlocking {
        val svc = service(pinned(product = "current-account"))
        svc.preload(request.accrualDate)
        assertThatThrownBy { accrual(svc) }
            .isInstanceOfSatisfying(ProductIrDecisionRefusedException::class.java) {
                assertThat(it.reason).isEqualTo(InterestIrDecisionService.IDENTITY_MISMATCH)
                assertThat(it.deterministic).isFalse()
            }
    }

    @Test
    fun `before the preload, and after a failed verification, a pinned accrual refuses and is never legacy`(): Unit =
        runBlocking {
            assertThatThrownBy { accrual(service(pinned())) }
                .isInstanceOf(ProductIrDecisionRefusedException::class.java)
                .hasMessageContaining(InterestIrDecisionService.NOT_PRELOADED)
            val unverified = service(pinned(), verifier = null)
            assertThat(unverified.preload(request.accrualDate)).isZero()
            assertThatThrownBy { accrual(unverified) }.hasMessageContaining(InterestIrDecisionService.NOT_PRELOADED)
            // A pin whose content hash is not the copy's is never loaded either.
            val wrongHash = service(pinned(hash = "d".repeat(64)))
            assertThat(wrongHash.preload(request.accrualDate)).isZero()
            assertThatThrownBy { accrual(wrongHash) }.hasMessageContaining(InterestIrDecisionService.NOT_PRELOADED)
        }

    @Test
    fun `an operator override or an unpinned account is not the revision's decision and stays legacy`(): Unit =
        runBlocking {
            val svc = service(pinned())
            svc.preload(request.accrualDate)
            assertThat(accrual(svc, config = UUID.randomUUID())).isNull()
            assertThat(accrual(service(Pins(null)))).isNull()
        }

    private fun gross(
        svc: InterestIrDecisionService,
        configs: Set<UUID>,
        total: BigDecimal = BigDecimal("12.345678"),
    ) = svc.capitalisationGross(
        account,
        "savings",
        "CZK",
        LocalDate.of(2028, 2, 29),
        total,
        configs,
    ).await().indefinitely()

    @Test
    fun `the capitalised gross of a pinned account is the IR's, rounded to the currency`(): Unit = runBlocking {
        val svc = service(pinned())
        svc.preload(request.accrualDate)
        assertThat(gross(svc, setOf(configId))).isEqualByComparingTo("12.35")
    }

    @Test
    fun `a zero-rate revision without a capitalise rule is eligible, and still refuses a non-zero total`(): Unit =
        runBlocking {
            val ir = ShadowFixtures.withoutCapitaliseRule(ShadowFixtures.withRate("0.0000000000"))
            val svc = service(pinned(rate = "0.000000000000000000")) { signed(it, ir) }
            assertThat(svc.preload(request.accrualDate)).isEqualTo(1)
            assertThat(accrual(svc)).isEqualByComparingTo("0")
            assertThat(gross(svc, setOf(configId), BigDecimal("0.000000"))).isEqualByComparingTo("0")
            assertThatThrownBy { gross(svc, setOf(configId), BigDecimal("0.000001")) }
                .isInstanceOfSatisfying(ProductIrDecisionRefusedException::class.java) {
                    assertThat(it.reason).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:capitalise-rule")
                    assertThat(it.deterministic).isTrue()
                }
        }

    @Test
    fun `a revision that pays any interest and has no capitalise rule is still not eligible`(): Unit = runBlocking {
        // The second rate is so small that the probe accrual itself rounds to zero.
        for (rate in listOf("0.0300000000", "0.0000000001")) {
            val ir = ShadowFixtures.withoutCapitaliseRule(ShadowFixtures.withRate(rate))
            val svc = service(pinned(rate = rate)) { signed(it, ir) }
            assertThat(svc.preload(request.accrualDate)).isZero()
            assertThat(svc.ineligibleReason(revisionId)).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:capitalise-rule")
        }
    }

    @Test
    fun `a conditional capitalise rule makes the revision not eligible instead of dropping accrued interest`(): Unit =
        runBlocking {
            val svc = service(pinned()) { signed(it, ShadowFixtures.withConditionalCapitalise("1000000.0000")) }
            assertThat(svc.preload(request.accrualDate)).isZero()
            assertThatThrownBy { gross(svc, setOf(configId)) }
                .isInstanceOfSatisfying(ProductIrDecisionRefusedException::class.java) {
                    assertThat(it.reason).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:conditional-capitalise")
                    assertThat(it.deterministic).isTrue()
                }
        }

    private fun gauge(name: String) = meters.get(name).gauge().value()

    @Test
    fun `a conditional accrue rule makes the revision not eligible instead of accruing nothing`(): Unit = runBlocking {
        val svc = service(pinned()) { signed(it, ShadowFixtures.withConditionalAccrue()) }
        assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isZero()
        assertThat(svc.preload(request.accrualDate)).isZero()
        assertThat(svc.ineligibleReason(revisionId)).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:conditional-accrue")
        assertThat(gauge(InterestIrDecisionService.PRELOAD_INELIGIBLE)).isEqualTo(1.0)
        assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT))
            .isEqualTo(preloadedAt.epochSecond.toDouble())
        assertThatThrownBy { accrual(svc) }.hasMessageContaining("conditional-accrue")
    }

    @Test
    fun `an IR that answers zero for an accrued total is refused, and only below one minor unit is zero its answer`():
        Unit =
        runBlocking {
            val drained = service(pinned()) { signed(it, ShadowFixtures.withMatureBeforeCapitalise()) }
            assertThat(drained.preload(request.accrualDate)).isZero()
            assertThat(drained.ineligibleReason(revisionId)).isEqualTo("PRODUCT_IR_RULE_UNMAPPED:shared-trigger")

            val decider = InterestIrDecider(comparator)
            fun decide(ir: String, total: String) = decider.capitalisation(
                ShadowFixtures.parse(ir),
                revisionId.toString(),
                account,
                "savings",
                "CZK",
                LocalDate.of(2028, 2, 29),
                BigDecimal(total),
            )
            // HALF_UP: 0.004999 is no money, 0.005 is one haler. A negative total is never settled as zero either.
            assertThat(decide(ShadowFixtures.SAVINGS_CZK, "0.004999")).isEqualByComparingTo("0")
            assertThat(decide(ShadowFixtures.SAVINGS_CZK, "0.005000")).isEqualByComparingTo("0.01")
            assertThatThrownBy { decide(ShadowFixtures.SAVINGS_CZK, "-1.000000") }
                .hasMessageContaining("zero-capitalisation")
        }

    @Test
    fun `a signed rate or day count that is not the pinned config's is not eligible, whichever is lower`(): Unit =
        runBlocking {
            suspend fun verdict(ir: String, pins: Pins): String? {
                val svc = service(pins) { signed(it, ir) }
                svc.preload(request.accrualDate)
                return svc.ineligibleReason(revisionId)
            }
            for (rate in listOf("0.0030000000", "0.0000000000", "-0.0300000000", "0.0300000001")) {
                assertThat(verdict(ShadowFixtures.withRate(rate), pinned())).isEqualTo("PRODUCT_IR_TERMS_MISMATCH:rate")
            }
            assertThat(verdict(ShadowFixtures.withDayCount("ACT_360"), pinned()))
                .isEqualTo("PRODUCT_IR_TERMS_MISMATCH:day-count")
            assertThat(verdict(ShadowFixtures.withDayCount("ACT_360"), pinned(dayCount = DayCount.ACT_360))).isNull()
            // A config that could not be read is refused, never assumed to agree.
            assertThat(verdict(ShadowFixtures.SAVINGS_CZK, pinned(rate = null)))
                .isEqualTo("PRODUCT_IR_TERMS_MISMATCH:rate")
            assertThat(verdict(ShadowFixtures.SAVINGS_CZK, pinned(dayCount = null)))
                .isEqualTo("PRODUCT_IR_TERMS_MISMATCH:day-count")
            val tiered = ShadowFixtures.withSingleTier("0.0300000000")
            assertThat(verdict(tiered, pinned())).isNull()
            assertThat(verdict(tiered, pinned(rate = "0.04"))).isEqualTo("PRODUCT_IR_TERMS_MISMATCH:rate")
        }

    @Test
    fun `a config whose rate changed after the preload refuses the decision`(): Unit = runBlocking {
        val pins = pinned()
        val svc = service(pins)
        assertThat(svc.preload(request.accrualDate)).isEqualTo(1)
        pins.ref = pins.ref!!.copy(annualRate = BigDecimal("0.04"))
        val refused = { call: () -> Unit ->
            assertThatThrownBy { call() }
                .isInstanceOfSatisfying(ProductIrDecisionRefusedException::class.java) {
                    assertThat(it.reason).isEqualTo("PRODUCT_IR_TERMS_MISMATCH:rate")
                    assertThat(it.deterministic).isTrue()
                }
        }
        refused { accrual(svc) }
        refused { gross(svc, setOf(configId)) }
    }

    @Test
    fun `a page of pins that may be cut off neither completes the preload nor drops a verdict`(): Unit = runBlocking {
        val pins = pinned()
        val svc = service(pins) {
            if (it == revisionId.toString()) signed(it, ShadowFixtures.withConditionalAccrue()) else signed(it)
        }
        svc.preload(request.accrualDate, limit = 1)
        assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isZero()
        pins.ref = sameTerms(UUID.randomUUID(), configId)
        svc.preload(request.accrualDate, limit = 1)
        assertThat(svc.ineligibleReason(revisionId)).isNotNull()
        svc.preload(request.accrualDate, limit = 2)
        assertThat(svc.ineligibleReason(revisionId)).isNull()
        assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isPositive()
    }

    /** A revision nobody is pinned to, of the reference product's terms. */
    private fun unused(use: RevisionUse, product: String = "savings") =
        sameTerms(UUID.randomUUID(), UUID.randomUUID()).copy(use = use, productId = product)

    @Test
    fun `a revision nobody is pinned to yet is preloaded, so the first accrual that pins to it is decided`(): Unit =
        runBlocking {
            val fresh = unused(RevisionUse.OPEN)
            val pins = Pins(null).apply { firstUse = listOf(fresh) }
            val svc = service(pins)
            assertThat(svc.preload(request.accrualDate)).isEqualTo(1)
            pins.ref = fresh.copy(use = RevisionUse.PINNED) // the accrual transaction has just written the pin
            assertThat(accrual(svc, config = fresh.configId!!)).isEqualByComparingTo("8.219180")
        }

    @Test
    fun `an open revision without an IR is held as not eligible once, and an ended one is not reported`(): Unit =
        runBlocking {
            val open = unused(RevisionUse.OPEN)
            val ended = unused(RevisionUse.ENDED)
            val unreachable = unused(RevisionUse.ENDED)
            val pins = pinned().apply { firstUse = listOf(open, ended, unreachable) }
            val svc = service(pins) {
                when (it) {
                    revisionId.toString() -> signed(it)
                    unreachable.revisionId.toString() -> error("catalog exploded")
                    else -> StoredRevisionIr(it, false, null, null, null)
                }
            }
            repeat(2) { svc.preload(request.accrualDate) }
            assertThat(svc.ineligibleReason(open.revisionId)).isEqualTo("PRODUCT_IR_NO_IR")
            assertThat(svc.ineligibleReason(ended.revisionId)).isEqualTo("PRODUCT_IR_NO_IR")
            assertThat(gauge(InterestIrDecisionService.PRELOAD_INELIGIBLE)).isEqualTo(1.0)
            assertThat(preloadRefusals("PRODUCT_IR_NO_IR")).isEqualTo(1.0)
            assertThat(preloadRefusals(InterestIrDecisionService.PRELOAD_ERROR)).isZero()
            assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isPositive()
            // Superseded meanwhile: no new account can meet it, so it stops being reported.
            pins.firstUse = listOf(open.copy(use = RevisionUse.ENDED))
            svc.preload(request.accrualDate)
            assertThat(gauge(InterestIrDecisionService.PRELOAD_INELIGIBLE)).isZero()
        }

    @Test
    fun `a pinned revision whose rate has ended is still reported, although it is listed as ended too`(): Unit =
        runBlocking {
            val pins = pinned()
            pins.firstUse = listOf(pins.ref!!.copy(use = RevisionUse.ENDED))
            val svc = service(pins) { signed(it, ShadowFixtures.withConditionalAccrue()) }
            svc.preload(request.accrualDate)
            assertThat(gauge(InterestIrDecisionService.PRELOAD_INELIGIBLE)).isEqualTo(1.0)
            assertThat(preloadRefusals("PRODUCT_IR_RULE_UNMAPPED:conditional-accrue")).isEqualTo(1.0)
        }

    @Test
    fun `an open revision that fails to load, or a cut-off page of them, holds the completion back`(): Unit =
        runBlocking {
            val open = unused(RevisionUse.OPEN)
            val pins = Pins(null).apply { firstUse = listOf(open) }
            var reachable = false
            val svc = service(pins) { if (reachable) signed(it) else error("catalog exploded") }
            svc.preload(request.accrualDate)
            assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isZero()
            assertThat(preloadRefusals(InterestIrDecisionService.PRELOAD_ERROR)).isEqualTo(1.0)
            reachable = true
            svc.preload(request.accrualDate, limit = 1)
            assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isZero()
            svc.preload(request.accrualDate)
            assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isPositive()
        }

    @Test
    fun `an unused revision of another product under the same product code does not block pinned accounts`(): Unit =
        runBlocking {
            val other = unused(RevisionUse.OPEN, product = "current-account")
            val pins = pinned().apply { firstUse = listOf(other) }
            val svc = service(pins)
            assertThat(svc.preload(request.accrualDate)).isEqualTo(2)
            assertThat(accrual(svc)).isEqualByComparingTo("8.219180")
            // Once an account is pinned to it as well, the code is bound to two products and both refuse.
            val both = Pins(pins.ref, listOf(other.copy(use = RevisionUse.PINNED)))
            val clash = service(both)
            clash.preload(request.accrualDate)
            assertThatThrownBy { accrual(clash) }.hasMessageContaining(InterestIrDecisionService.IDENTITY_MISMATCH)
        }

    @Test
    fun `re-pinning to a sound revision clears the not eligible gauge`(): Unit = runBlocking {
        val sound = UUID.randomUUID()
        val pins = pinned()
        val svc = service(pins) {
            if (it == sound.toString()) signed(it) else signed(it, ShadowFixtures.withConditionalAccrue())
        }
        svc.preload(request.accrualDate)
        assertThat(gauge(InterestIrDecisionService.PRELOAD_INELIGIBLE)).isEqualTo(1.0)
        pins.ref = sameTerms(sound, configId)
        assertThat(svc.preload(request.accrualDate)).isEqualTo(1)
        assertThat(gauge(InterestIrDecisionService.PRELOAD_INELIGIBLE)).isZero()
    }

    @Test
    fun `a preload in which a revision failed with an error is not reported as completed`(): Unit = runBlocking {
        val svc = service(pinned()) { error("catalog exploded") }
        svc.preload(request.accrualDate)
        assertThat(gauge(InterestIrDecisionService.PRELOAD_COMPLETED_AT)).isZero()
    }

    @Test
    fun `a set holding any operator-override accrual is not the revision's to capitalise and stays legacy`(): Unit =
        runBlocking {
            val svc = service(pinned())
            svc.preload(request.accrualDate)
            assertThat(gross(svc, setOf(configId, UUID.randomUUID()))).isNull()
            assertThat(gross(svc, setOf(UUID.randomUUID()))).isNull()
        }
}
