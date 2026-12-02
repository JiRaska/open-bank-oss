// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.Combinators
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import org.assertj.core.api.Assertions.assertThat
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0400 D4, property form: whenever the rule lets an edit through without SCA, the new mandate
 * is pointwise no looser than the old one, judged by an oracle written independently of the rule.
 */
class McpSpendingMandateNarrowingPropertyTest {

    @Property(tries = 2000)
    fun `an SCA-free edit is never looser on any dimension`(
        @ForAll("mandates") old: McpSpendingMandate,
        @ForAll("mandates") candidate: McpSpendingMandate,
    ) {
        val next = candidate.copy(grantId = old.grantId)
        if (!old.requiresScaToBecome(next)) {
            assertThat(pointwiseNoLooser(old, next)).`as`("old=%s next=%s", old, next).isTrue()
        }
    }

    @Property(tries = 500)
    fun `an identical mandate never needs SCA`(@ForAll("mandates") m: McpSpendingMandate) {
        assertThat(m.requiresScaToBecome(m.copy(revision = m.revision + 1))).isFalse()
    }

    /** The oracle: +inf for null, the same window, a payee set that can only shrink. */
    private fun pointwiseNoLooser(old: McpSpendingMandate, next: McpSpendingMandate): Boolean {
        fun le(n: BigDecimal?, o: BigDecimal?) = o == null || (n != null && n <= o)
        fun leTime(n: OffsetDateTime?, o: OffsetDateTime?) = o == null || (n != null && !n.isAfter(o))
        val rank = mapOf(
            MandatePayeePolicy.LISTED_PAYEES to 0,
            MandatePayeePolicy.KNOWN_PAYEES to 1,
            MandatePayeePolicy.ANY_PAYEE to 2,
        )
        val payees = when {
            rank.getValue(next.payeePolicy) > rank.getValue(old.payeePolicy) -> false
            next.payeePolicy == MandatePayeePolicy.LISTED_PAYEES && old.payeePolicy == MandatePayeePolicy.LISTED_PAYEES ->
                old.listedPayeeIbans.containsAll(next.listedPayeeIbans)
            else -> true
        }
        return next.currency == old.currency &&
            le(next.maxPerPayment, old.maxPerPayment) &&
            le(next.maxPerPeriod, old.maxPerPeriod) &&
            next.period == old.period &&
            leTime(next.expiresAt, old.expiresAt) &&
            payees
    }

    @Provide
    fun mandates(): Arbitrary<McpSpendingMandate> {
        val amount: Arbitrary<BigDecimal?> = Arbitraries.of("1.00", "100.00", "1000.00", "5000.00")
            .map { BigDecimal(it) }.injectNull(0.3)
        val period: Arbitrary<Duration?> = Arbitraries.of(1L, 7L, 14L, 31L).map { Duration.ofDays(it) }
        val expiry: Arbitrary<OffsetDateTime?> = Arbitraries.of(1L, 7L, 30L).map { BASE.plusDays(it) }.injectNull(0.3)
        val payees = Arbitraries.subsetOf(IBANS)
        val policy = Arbitraries.of(MandatePayeePolicy::class.java)
        val currency = Arbitraries.of("CZK", "EUR")
        return Combinators.combine(amount, amount, period, expiry, payees, policy, currency)
            .`as` { perPayment, perPeriod, p, exp, listed, pol, cur ->
                val listedSet = if (pol == MandatePayeePolicy.LISTED_PAYEES) listed.ifEmpty { setOf(IBANS.first()) } else emptySet()
                McpSpendingMandate(
                    id = UUID.randomUUID(),
                    grantId = GRANT,
                    currency = cur,
                    maxPerPayment = perPayment,
                    maxPerPeriod = perPeriod,
                    period = if (perPeriod == null) null else p,
                    payeePolicy = pol,
                    listedPayeeIbans = listedSet,
                    expiresAt = exp,
                )
            }
    }

    private companion object {
        val BASE: OffsetDateTime = OffsetDateTime.of(2026, 12, 2, 0, 0, 0, 0, ZoneOffset.UTC)
        val GRANT: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val IBANS = setOf("CZ6508000000192000145399", "CZ6907101781240000004159", "DE89370400440532013000")
    }
}
