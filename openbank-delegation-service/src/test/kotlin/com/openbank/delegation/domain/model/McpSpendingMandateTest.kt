// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class McpSpendingMandateTest {
    private val now = OffsetDateTime.of(2026, 12, 2, 10, 0, 0, 0, ZoneOffset.UTC)
    private val payee = "CZ6508000000192000145399"
    private val other = "CZ6907101781240000004159"

    private fun mandate(
        perPayment: String? = "2000.00",
        perPeriod: String? = "5000.00",
        policy: MandatePayeePolicy = MandatePayeePolicy.ANY_PAYEE,
        listed: Set<String> = emptySet(),
        expiresAt: OffsetDateTime? = now.plusDays(30),
    ) = McpSpendingMandate(
        id = UUID.randomUUID(),
        grantId = UUID.fromString("00000000-0000-4000-8000-000000000001"),
        currency = "CZK",
        maxPerPayment = perPayment?.let(::BigDecimal),
        maxPerPeriod = perPeriod?.let(::BigDecimal),
        period = perPeriod?.let { Duration.ofDays(7) },
        payeePolicy = policy,
        listedPayeeIbans = listed,
        expiresAt = expiresAt,
    )

    private fun McpSpendingMandate.check(
        amount: String,
        committed: String = "0",
        iban: String? = payee,
        currency: String = "CZK",
        known: Set<String> = emptySet(),
    ) = evaluate(iban, BigDecimal(amount), currency, BigDecimal(committed), { known }, now)

    @Test
    fun `admits a payment inside every limit`() {
        assertThat(mandate().check("2000.00", committed = "3000.00")).isNull()
    }

    @Test
    fun `refuses above the per-payment limit`() {
        assertThat(mandate().check("2000.01")).isEqualTo(MandateRefusal.PER_PAYMENT_LIMIT)
    }

    @Test
    fun `refuses when the rolling total would be exceeded`() {
        assertThat(mandate().check("1000.00", committed = "4000.01")).isEqualTo(MandateRefusal.PERIOD_LIMIT)
    }

    @Test
    fun `refuses another currency, an expired mandate and an unlisted payee`() {
        assertThat(mandate().check("10.00", currency = "EUR")).isEqualTo(MandateRefusal.CURRENCY_NOT_ALLOWED)
        assertThat(mandate(expiresAt = now).check("10.00")).isEqualTo(MandateRefusal.MANDATE_EXPIRED)
        val listed = mandate(policy = MandatePayeePolicy.LISTED_PAYEES, listed = setOf(payee))
        assertThat(listed.check("10.00")).isNull()
        assertThat(listed.check("10.00", iban = other)).isEqualTo(MandateRefusal.PAYEE_NOT_ALLOWED)
    }

    @Test
    fun `the grant's validTo caps the mandate expiry`() {
        val m = mandate(expiresAt = now.plusDays(30))
        val noLater = BigDecimal("10.00")
        assertThat(m.evaluate(payee, noLater, "CZK", BigDecimal.ZERO, { emptySet() }, now, grantValidTo = now))
            .isEqualTo(MandateRefusal.MANDATE_EXPIRED)
        val later = now.plusDays(1)
        assertThat(m.evaluate(payee, noLater, "CZK", BigDecimal.ZERO, { emptySet() }, now, grantValidTo = later))
            .isNull()
        assertThat(mandate(expiresAt = null).effectiveExpiry(now)).isEqualTo(now)
    }

    @Test
    fun `known payees are the trusted-payee set read at decision time`() {
        val known = mandate(policy = MandatePayeePolicy.KNOWN_PAYEES)
        assertThat(known.check("10.00", known = setOf(payee))).isNull()
        assertThat(known.check("10.00", known = emptySet())).isEqualTo(MandateRefusal.PAYEE_NOT_ALLOWED)
    }

    @Test
    fun `an own-account transfer has no payee to restrict`() {
        val listed = mandate(policy = MandatePayeePolicy.LISTED_PAYEES, listed = setOf(payee))
        assertThat(listed.check("10.00", iban = null)).isNull()
    }

    @Test
    fun `only a change that is the same or stricter on every dimension is SCA-free`() {
        val base = mandate(policy = MandatePayeePolicy.LISTED_PAYEES, listed = setOf(payee, other))
        assertThat(base.needsSca(base)).isFalse()
        assertThat(base.needsSca(base.copy(maxPerPayment = BigDecimal("1000.00")))).isFalse()
        assertThat(base.needsSca(base.copy(maxPerPeriod = BigDecimal("4000.00")))).isFalse()
        assertThat(base.needsSca(base.copy(expiresAt = now.plusDays(1)))).isFalse()
        assertThat(base.needsSca(base.copy(listedPayeeIbans = setOf(payee)))).isFalse()
        assertThat(base.needsSca(base.copy(maxPerPayment = BigDecimal("2000.01")))).isTrue()
        assertThat(base.needsSca(base.copy(expiresAt = now.plusDays(31)))).isTrue()
        assertThat(
            base.needsSca(base.copy(payeePolicy = MandatePayeePolicy.KNOWN_PAYEES, listedPayeeIbans = emptySet())),
        ).isTrue()
        val listed = mandate(policy = MandatePayeePolicy.LISTED_PAYEES, listed = setOf(payee))
        assertThat(listed.needsSca(listed.copy(listedPayeeIbans = setOf(other)))).isTrue()
    }

    @Test
    fun `payee rules are sets - KNOWN to LISTED is SCA-free only for currently trusted payees`() {
        val known = mandate(policy = MandatePayeePolicy.KNOWN_PAYEES)
        val toListed = known.copy(payeePolicy = MandatePayeePolicy.LISTED_PAYEES, listedPayeeIbans = setOf(other))
        assertThat(known.requiresScaToBecome(toListed, setOf("cz69 0710 1781 2400 0000 4159"))).isFalse()
        assertThat(known.requiresScaToBecome(toListed, setOf(payee))).isTrue()
        assertThat(known.requiresScaToBecome(toListed, null)).`as`("lookup failed: fail safe").isTrue()
        val listed = mandate(policy = MandatePayeePolicy.LISTED_PAYEES, listed = setOf(payee))
        val toKnown = listed.copy(payeePolicy = MandatePayeePolicy.KNOWN_PAYEES, listedPayeeIbans = emptySet())
        assertThat(listed.requiresScaToBecome(toKnown, setOf(payee))).isTrue()
        val any = mandate()
        assertThat(any.requiresScaToBecome(toKnown.copy(maxPerPayment = any.maxPerPayment), null)).isFalse()
    }

    @Test
    fun `any period change needs SCA - the same total over a shorter window is more spend per day`() {
        val week = mandate()
        assertThat(week.needsSca(week.copy(period = Duration.ofDays(1)))).isTrue()
        assertThat(week.needsSca(week.copy(period = Duration.ofDays(14)))).isTrue()
    }

    @Test
    fun `null limits are unlimited - value to null widens, null to value narrows`() {
        val limited = mandate()
        val unlimited = mandate(perPayment = null, perPeriod = null, expiresAt = null)
        assertThat(limited.needsSca(limited.copy(maxPerPayment = null))).isTrue()
        assertThat(limited.needsSca(limited.copy(maxPerPeriod = null, period = null))).isTrue()
        assertThat(limited.needsSca(limited.copy(expiresAt = null))).isTrue()
        assertThat(unlimited.needsSca(unlimited.copy(maxPerPayment = BigDecimal("10.00")))).isFalse()
        assertThat(unlimited.needsSca(unlimited.copy(expiresAt = now))).isFalse()
        // Adding a period total also introduces a period: a window change, so SCA. Fail-safe, not minimal.
        assertThat(
            unlimited.needsSca(unlimited.copy(maxPerPeriod = BigDecimal("10.00"), period = Duration.ofDays(7))),
        ).isTrue()
    }

    @Test
    fun `every constructor property is named by the narrowing rule`() {
        val params = McpSpendingMandate::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()
        assertThat(params).isEqualTo(McpSpendingMandate.NARROWING_DIMENSIONS)
    }

    private fun McpSpendingMandate.needsSca(next: McpSpendingMandate) = requiresScaToBecome(next, emptySet())

    @Test
    fun `the widening hash changes with every component`() {
        val base = mandate()
        assertThat(base.canonicalSha256()).hasSize(64).isEqualTo(base.copy(revision = 3).canonicalSha256())
        assertThat(base.copy(maxPerPayment = BigDecimal("2000.01")).canonicalSha256())
            .isNotEqualTo(base.canonicalSha256())
    }

    @Test
    fun `rejects malformed mandates`() {
        assertThatThrownBy { mandate(perPeriod = null).copy(period = Duration.ofDays(7)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { mandate(policy = MandatePayeePolicy.LISTED_PAYEES) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { mandate().copy(currency = "USD") }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
