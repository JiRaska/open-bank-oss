// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * How large a decimal may be before the edge computes with it or writes it out. Checked on length,
 * scale and digit count only, never by expanding the value. Anything outside reads as null, exactly
 * like a value that is no decimal at all.
 */
internal data class DecimalBounds(val length: Int, val integerDigits: Int, val fractionDigits: Int) {
    fun parse(text: String): BigDecimal? = text.takeIf { it.length <= length }?.toBigDecimalOrNull()?.takeIf(::holds)

    /** A JSON number or a decimal string. */
    fun parse(node: JsonNode?): BigDecimal? = when {
        node == null -> null
        node.isTextual -> parse(node.textValue())
        node.isNumber -> runCatching { node.decimalValue() }.getOrNull()?.takeIf(::holds)
        else -> null
    }

    /** A string as the client wrote it, a number in plain notation. */
    fun text(node: JsonNode?): String? = parse(node)?.let { value ->
        node?.takeIf { it.isTextual }?.textValue() ?: value.toPlainString()
    }

    /**
     * Whether a co-signer can sign this amount: sca-service signs an approval with exactly two
     * fractional digits in every currency and refuses an amount that needs more.
     */
    fun signable(text: String): Boolean =
        parse(text)?.let { it.stripTrailingZeros().scale() <= SIGNED_FRACTION_DIGITS } ?: false

    private fun holds(value: BigDecimal): Boolean =
        value.precision().toLong() - value.scale() <= integerDigits && value.scale() <= fractionDigits

    companion object {
        private const val SIGNED_FRACTION_DIGITS = 2

        /**
         * An amount of money sent by a client. 15 integer digits still fit a 64-bit count of minor
         * units, and the longest plain form has the 30 characters an SCA challenge can store.
         */
        val MONEY = DecimalBounds(length = 30, integerDigits = 15, fractionDigits = 14)

        /** Any other decimal the edge projects, such as a rate or a number of units. */
        val ANY = DecimalBounds(length = 100, integerDigits = 30, fractionDigits = 60)
    }
}
