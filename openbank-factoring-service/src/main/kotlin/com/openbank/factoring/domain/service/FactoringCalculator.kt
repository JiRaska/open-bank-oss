// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.factoring.domain.service

import com.openbank.factoring.domain.model.FundingQuote
import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import java.math.RoundingMode

object FactoringCalculator {
    fun quote(invoiceAmount: Money, terms: FundingTerms): FundingQuote {
        require(invoiceAmount > Money.ZERO) { "Invoice amount must be positive" }
        val advance = Money.czk(
            invoiceAmount.amount.multiply(terms.advanceRate).setScale(2, RoundingMode.HALF_UP).toPlainString(),
        )
        val fee = Money.czk(
            invoiceAmount.amount.multiply(terms.feeRate).setScale(2, RoundingMode.HALF_UP).toPlainString(),
        )
        val reserve = invoiceAmount - advance
        return FundingQuote(advance, fee, reserve, reserve - fee)
    }

    /** Seller money still held: the release agreed at funding, less credit notes already taken from it. */
    fun reserveBalance(receivable: Receivable, terms: FundingTerms): Money =
        quote(receivable.originalValue, terms).reserveRelease - receivable.creditedAmount

    fun remainingAfterCredit(originalValue: Money, collected: Money, creditNote: Money): Money {
        require(creditNote > Money.ZERO) { "Credit note must be positive" }
        require(collected + creditNote <= originalValue) {
            "Collected cash plus credit note cannot exceed original invoice value"
        }
        return originalValue - collected - creditNote
    }
}
