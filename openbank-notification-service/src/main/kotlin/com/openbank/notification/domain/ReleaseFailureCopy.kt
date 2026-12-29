// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.domain

/**
 * A stored `PAYMENT_RELEASE_FAILED` body as the customer reads it. The payment, the business and the
 * language stay as stored; between the two fixed sentences nothing is shown.
 */
object ReleaseFailureCopy {
    /** The closing tag cannot occur in a rendered value, which is HTML-escaped, so each match is the copy's own. */
    private val SENTENCES = listOf(
        "</b> byla podepsaná, ale banka ji neprovedla." to " Peníze z účtu neodešly.</p>",
        "</b> was fully signed, but the bank could not execute it." to " No money has left the account.</p>",
    )

    private const val DEFAULT =
        "<h2>Payment not sent</h2><p>The payment was fully signed, but the bank could not execute it. " +
            "No money has left the account.</p>"

    /** Any text that does not have the expected shape reads as the plain default. */
    fun forCustomer(stored: String): String {
        val (outcome, ending) = SENTENCES.firstOrNull { (outcome, _) -> outcome in stored } ?: return DEFAULT
        return stored.substringBefore(outcome) + outcome + ending
    }
}
