// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.math.BigDecimal

// The readers return ONE transaction, so a message carrying more must be refused rather than
// answered from its first: the rest would be dropped with nothing to show for it.

/**
 * The message's one [local] element. Refused: none in the expected namespace; more than one element of that local name
 * anywhere in the document, whatever its namespace or depth; a `GrpHdr/NbOfTxs` that is not numerically 1.
 */
internal fun StaxMessage.Field.singleTransaction(local: String, fail: (String) -> Nothing): StaxMessage.Field {
    val found = firstByLocal(local) ?: fail("missing required element: $local")
    // Counted in any namespace: a look-alike elsewhere would never be read, so it must not pass unnoticed.
    val total = countAcrossNamespaces(local)
    val header = firstByLocal("GrpHdr")
    val declared = header?.firstByLocal("NbOfTxs")?.textContent?.trim()
    checkTransactionCount(local, total, declared, fail)
    return found
}

internal fun checkTransactionCount(local: String, total: Int, declared: String?, fail: (String) -> Nothing) {
    if (total > 1) fail("carries $total $local elements, exactly one is supported")
    if (declared != null && !(COUNT.matches(declared) && declared.toLong() == 1L)) fail("declares NbOfTxs other than 1")
}

/** A positive ISO 20022 amount: plain decimal notation, at most 18 digits of which 5 are fraction. */
internal fun positiveAmount(text: String, field: String, fail: (String) -> Nothing): BigDecimal {
    if (!PLAIN_DECIMAL.matches(text)) fail("$field is not a plain decimal amount")
    val amount = BigDecimal(text)
    if (amount.signum() <= 0) fail("$field must be greater than zero")
    // The XSD limits are on the value, so insignificant zeros do not count.
    val value = amount.stripTrailingZeros()
    val fraction = maxOf(value.scale(), 0)
    val integer = maxOf(value.precision() - value.scale(), 0)
    if (fraction > MAX_FRACTION_DIGITS || integer + fraction > MAX_TOTAL_DIGITS) {
        fail("$field exceeds $MAX_TOTAL_DIGITS digits, $MAX_FRACTION_DIGITS of them fraction")
    }
    return amount
}

private val COUNT = Regex("[0-9]{1,15}")
private val PLAIN_DECIMAL = Regex("[0-9]+(\\.[0-9]+)?")
private const val MAX_TOTAL_DIGITS = 18
private const val MAX_FRACTION_DIGITS = 5
