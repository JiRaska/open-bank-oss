// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.domain

import com.openbank.notification.domain.model.NotificationLanguage

/**
 * Customer copy for an account the bank restricted. It says that the account is restricted and what
 * the customer can do. It is the same for every restriction and takes no reason.
 */
object AccountRestrictionCopy {
    private val ACCOUNT_NUMBER = Regex("<b>([^<]*)</b>")

    /** [accountNumber] is already HTML-escaped by the caller. */
    fun render(accountNumber: String, language: NotificationLanguage?): Pair<String, String> =
        if (language == NotificationLanguage.CS) {
            "Váš účet u OpenBank byl zmrazen" to
                "<h2>Účet je zmrazen</h2><p>Přístup k účtu <b>$accountNumber</b> je dočasně pozastaven. " +
                "Obraťte se prosím na podporu.</p>"
        } else {
            "Your OpenBank account has been frozen" to
                "<h2>Account Frozen</h2><p>Access to your account <b>$accountNumber</b> has been " +
                "temporarily suspended. Please contact support.</p>"
        }

    /** A stored body as the customer reads it: current copy unchanged, any other text as current copy. */
    fun forCustomer(stored: String): String {
        val accountNumber = ACCOUNT_NUMBER.find(stored)?.groupValues?.get(1).orEmpty()
        val current = listOf(NotificationLanguage.CS, NotificationLanguage.EN).map { render(accountNumber, it).second }
        return if (stored in current) stored else render(accountNumber, null).second
    }
}
