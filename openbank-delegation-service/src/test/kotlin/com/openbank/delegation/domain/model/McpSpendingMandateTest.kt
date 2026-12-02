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
    fun `lowering is a narrowing, raising or loosening is a widening`() {
        val base = mandate(policy = MandatePayeePolicy.LISTED_PAYEES, listed = setOf(payee))
        assertThat(base.isWidenedBy(base.copy(maxPerPayment = BigDecimal("1000.00")))).isFalse()
        assertThat(base.isWidenedBy(base.copy(expiresAt = now.plusDays(1)))).isFalse()
        assertThat(base.isWidenedBy(base.copy(maxPerPayment = BigDecimal("2000.01")))).isTrue()
        assertThat(base.isWidenedBy(base.copy(maxPerPayment = null))).isTrue()
        assertThat(base.isWidenedBy(base.copy(maxPerPeriod = null, period = null))).isTrue()
        assertThat(base.isWidenedBy(base.copy(period = Duration.ofDays(14)))).isFalse()
        assertThat(base.isWidenedBy(base.copy(expiresAt = now.plusDays(31)))).isTrue()
        assertThat(base.isWidenedBy(base.copy(listedPayeeIbans = setOf(payee, other)))).isTrue()
        assertThat(
            base.isWidenedBy(base.copy(payeePolicy = MandatePayeePolicy.ANY_PAYEE, listedPayeeIbans = emptySet())),
        ).isTrue()
    }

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
