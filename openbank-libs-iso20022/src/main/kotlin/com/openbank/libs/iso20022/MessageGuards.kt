// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.w3c.dom.Element
import java.math.BigDecimal

// The readers return ONE transaction, so a message carrying more must be refused rather than
// answered from its first: the rest would be dropped with nothing to show for it.

/** The only [local] element of the message; `GrpHdr/NbOfTxs`, when present, must say 1 too. */
internal fun Element.singleTransaction(namespace: String, local: String, fail: (String) -> Nothing): Element {
    val found = getElementsByTagNameNS(namespace, local)
    if (found.length == 0) fail("missing required element: $local")
    if (found.length > 1) fail("carries ${found.length} $local elements, exactly one is supported")
    val header = getElementsByTagNameNS(namespace, "GrpHdr").item(0) as? Element
    val declared = header?.getElementsByTagNameNS(namespace, "NbOfTxs")?.item(0)?.textContent?.trim()
    if (declared != null && !(COUNT.matches(declared) && declared.toLong() == 1L)) fail("declares NbOfTxs other than 1")
    val transaction = found.item(0) as Element
    // A same-named sibling in another namespace would never be read, so it must not pass unnoticed.
    val siblings = transaction.parentNode.childNodes
    if ((0 until siblings.length).count { siblings.item(it).localName == local } > 1) {
        fail("carries a second $local element in another namespace")
    }
    return transaction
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
