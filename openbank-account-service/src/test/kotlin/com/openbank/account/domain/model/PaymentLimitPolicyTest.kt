// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model

import com.openbank.account.infrastructure.config.ConfiguredPaymentLimitDefaults
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant

class PaymentLimitPolicyTest {

    private val czk = CurrencyCode.of("CZK")
    private val limits = PaymentLimits(money("100"), money("250"))

    private fun money(amount: String, currency: String = "CZK") = Money.of(amount, currency)

    private fun refusal(amount: Money, used: String = "0", limits: PaymentLimits? = this.limits) =
        PaymentLimitPolicy.refusal(czk, amount, limits, money(used))

    @Test
    fun `an amount equal to the limit fits and one minor unit more does not`() {
        assertThat(refusal(money("100.00"))).isNull()
        assertThat(refusal(money("100.01"))).isEqualTo(PaymentLimitRefusal.PER_PAYMENT)
        assertThat(refusal(money("50.00"), used = "200.00")).isNull()
        assertThat(refusal(money("50.01"), used = "200.00")).isEqualTo(PaymentLimitRefusal.PER_DAY)
    }

    @Test
    fun `another currency and missing limits are refused, never waved through`() {
        assertThat(refusal(money("1", "EUR"))).isEqualTo(PaymentLimitRefusal.CURRENCY_MISMATCH)
        assertThat(refusal(money("1"), limits = null)).isEqualTo(PaymentLimitRefusal.NOT_CONFIGURED)
    }

    @Test
    fun `the day starts at midnight in the bank's zone, across both clock changes`() {
        assertThat(PaymentLimitPolicy.dayStart(Instant.parse("2026-07-01T22:30:00Z")))
            .isEqualTo(Instant.parse("2026-07-01T22:00:00Z"))
        assertThat(PaymentLimitPolicy.dayStart(Instant.parse("2026-01-10T22:30:00Z")))
            .isEqualTo(Instant.parse("2026-01-09T23:00:00Z"))
        assertThat(PaymentLimitPolicy.dayStart(Instant.parse("2026-03-29T12:00:00Z")))
            .isEqualTo(Instant.parse("2026-03-28T23:00:00Z"))
        assertThat(PaymentLimitPolicy.dayStart(Instant.parse("2026-10-25T12:00:00Z")))
            .isEqualTo(Instant.parse("2026-10-24T22:00:00Z"))
    }

    @Test
    fun `configured limits are read per currency and unset means none`() {
        val parsed = ConfiguredPaymentLimitDefaults.parse("CZK:100:250, EUR:4:10")
        assertThat(parsed[czk]).isEqualTo(limits)
        assertThat(parsed[CurrencyCode.of("EUR")]).isEqualTo(PaymentLimits(money("4", "EUR"), money("10", "EUR")))
        assertThat(ConfiguredPaymentLimitDefaults.parse("")).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["CZK:100", "CZK:100:", "CZK:0:10", "CZK:-1:10", "CZK:300:250", "CZK:1:2,CZK:1:3", "CZK:x:2"],
    )
    fun `a malformed value is refused`(value: String) {
        assertThatThrownBy { ConfiguredPaymentLimitDefaults.parse(value) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
