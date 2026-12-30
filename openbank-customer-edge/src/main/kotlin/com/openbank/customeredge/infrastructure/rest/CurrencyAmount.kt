// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import java.math.BigDecimal
import java.math.RoundingMode
import com.openbank.libs.domain.money.CurrencyCode as IsoCurrency

/** How many decimals the ISO 4217 [currency] has, or null when it is unknown or has no minor unit. */
internal fun fractionDigitsOf(currency: String?): Int? =
    currency?.let { runCatching { IsoCurrency.of(it.trim()).defaultFractionDigits }.getOrNull() }

/** An amount of money that is exact in its currency's own minor unit: 100 JPY is 100, 1.234 KWD is 1234. */
internal data class CurrencyAmount(val currency: String, val minorUnits: Long) {
    companion object {
        /**
         * Null when the currency is unknown, or when the amount is not positive, needs more decimals
         * than the currency has, or does not fit a 64-bit count. Never rounds and never defaults.
         */
        fun parse(amount: String?, currency: String?): CurrencyAmount? {
            val digits = fractionDigitsOf(currency) ?: return null
            val value = amount?.let(DecimalBounds.MONEY::parse)?.takeIf { it.signum() > 0 } ?: return null
            val minor = runCatching {
                value.setScale(digits, RoundingMode.UNNECESSARY).unscaledValue().longValueExact()
            }.getOrNull() ?: return null
            return CurrencyAmount(IsoCurrency.of(currency.orEmpty().trim()).code, minor)
        }

        /** [value] rounded down to the minor unit of a currency with [digits] decimals. */
        fun roundDown(value: BigDecimal, digits: Int): BigDecimal = value.setScale(digits, RoundingMode.DOWN)
    }
}
