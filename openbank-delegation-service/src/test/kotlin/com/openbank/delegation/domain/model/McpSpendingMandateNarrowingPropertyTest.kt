// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.random.Random

/**
 * ADR-0400 D4, property form: whenever the rule lets an edit through without SCA, the new mandate
 * is pointwise no looser than the old one, judged by an oracle written independently of the rule.
 *
 * Generated with a seeded [Random] over a small closed domain, not a property-testing library:
 * the domain is tiny, a fixed seed makes every failure reproducible, and no new dependency enters
 * a money-path service (supply-chain review, Gradle verification metadata).
 */
class McpSpendingMandateNarrowingPropertyTest {

    /**
     * Each policy as an explicit finite set over [UNIVERSE] (every IBAN this test can name), with a
     * random trusted subset: ANY = the universe, KNOWN = trusted, LISTED = the list. The oracle never
     * calls the implementation and knows no order between policies.
     */
    private fun allowed(m: McpSpendingMandate, trusted: Set<String>): Set<String> = when (m.payeePolicy) {
        MandatePayeePolicy.ANY_PAYEE -> UNIVERSE
        MandatePayeePolicy.KNOWN_PAYEES -> trusted
        MandatePayeePolicy.LISTED_PAYEES -> m.listedPayeeIbans
    }

    private fun forAllPairs(tries: Int, check: (McpSpendingMandate, McpSpendingMandate, Set<String>) -> Unit) {
        val random = Random(SEED)
        repeat(tries) {
            val old = mandate(random)
            val next = mandate(random).copy(grantId = old.grantId)
            check(old, next, UNIVERSE.filter { random.nextBoolean() }.toSet())
        }
    }

    @Test
    fun `an SCA-free edit never enlarges the payee set nor loosens any limit`() {
        var scaFree = 0
        forAllPairs(TRIES) { old, next, trusted ->
            if (!old.requiresScaToBecome(next, trusted)) {
                scaFree++
                assertThat(allowed(old, trusted)).`as`("old=%s next=%s trusted=%s", old, next, trusted)
                    .containsAll(allowed(next, trusted))
                assertThat(limitsNoLooser(old, next)).`as`("old=%s next=%s", old, next).isTrue()
            }
        }
        // The property is vacuous if the generator never produces an SCA-free edit.
        assertThat(scaFree).isGreaterThan(MIN_SCA_FREE)
    }

    @Test
    fun `a failed trusted-payee lookup never saves an SCA`() {
        forAllPairs(TRIES) { old, next, trusted ->
            if (old.requiresScaToBecome(next, trusted)) {
                assertThat(old.requiresScaToBecome(next, null)).`as`("old=%s next=%s", old, next).isTrue()
            }
        }
    }

    @Test
    fun `an identical mandate never needs SCA`() {
        forAllPairs(TRIES) { old, _, trusted ->
            assertThat(old.requiresScaToBecome(old.copy(revision = old.revision + 1), trusted)).isFalse()
        }
    }

    /** +inf for null, the same window, the same currency. */
    private fun limitsNoLooser(old: McpSpendingMandate, next: McpSpendingMandate): Boolean {
        fun le(n: BigDecimal?, o: BigDecimal?) = o == null || (n != null && n <= o)
        fun leTime(n: OffsetDateTime?, o: OffsetDateTime?) = o == null || (n != null && !n.isAfter(o))
        return next.currency == old.currency &&
            le(next.maxPerPayment, old.maxPerPayment) &&
            le(next.maxPerPeriod, old.maxPerPeriod) &&
            next.period == old.period &&
            leTime(next.expiresAt, old.expiresAt)
    }

    private fun <T> Random.pick(values: List<T>): T = values[nextInt(values.size)]

    private fun mandate(r: Random): McpSpendingMandate {
        val policy = r.pick(MandatePayeePolicy.entries)
        val perPeriod = r.pick(AMOUNTS)
        val listed = if (policy == MandatePayeePolicy.LISTED_PAYEES) {
            UNIVERSE.filter { r.nextBoolean() }.toSet().ifEmpty { setOf(UNIVERSE.first()) }
        } else {
            emptySet()
        }
        return McpSpendingMandate(
            id = UUID.randomUUID(),
            grantId = GRANT,
            currency = r.pick(listOf("CZK", "EUR")),
            maxPerPayment = r.pick(AMOUNTS),
            maxPerPeriod = perPeriod,
            period = if (perPeriod == null) null else Duration.ofDays(r.pick(listOf(1L, 7L, 14L, 31L))),
            payeePolicy = policy,
            listedPayeeIbans = listed,
            expiresAt = r.pick(listOf(null, 1L, 7L, 30L))?.let { BASE.plusDays(it) },
        )
    }

    private companion object {
        const val SEED = 400L
        const val TRIES = 20_000
        const val MIN_SCA_FREE = 50
        val AMOUNTS: List<BigDecimal?> =
            listOf(null, "1.00", "100.00", "1000.00", "5000.00").map { it?.let(::BigDecimal) }
        val BASE: OffsetDateTime = OffsetDateTime.of(2026, 12, 2, 0, 0, 0, 0, ZoneOffset.UTC)
        val GRANT: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val UNIVERSE: Set<String> = setOf(
            "CZ6508000000192000145399",
            "CZ6907101781240000004159",
            "DE89370400440532013000",
            "SK3112000000198742637541",
            "AT611904300234573201",
        )
    }
}
