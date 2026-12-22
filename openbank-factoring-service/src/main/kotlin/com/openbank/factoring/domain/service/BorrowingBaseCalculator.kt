// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.service

import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money

data class Availability(
    val facilityHeadroom: Money,
    val debtorHeadroom: Money,
    val eligibleAdvance: Money,
    val availableAdvance: Money,
)

object BorrowingBaseCalculator {
    fun availability(
        facilityLimit: Money,
        facilityExposure: Money,
        debtorLimit: Money,
        debtorExposure: Money,
        invoiceValue: Money,
        terms: FundingTerms,
    ): Availability {
        require(facilityExposure <= facilityLimit) { "Facility exposure exceeds its limit" }
        require(debtorExposure <= debtorLimit) { "Debtor exposure exceeds its limit" }
        val facilityHeadroom = facilityLimit - facilityExposure
        val debtorHeadroom = debtorLimit - debtorExposure
        val eligibleAdvance = FactoringCalculator.quote(invoiceValue, terms).advance
        val available = minOf(facilityHeadroom, debtorHeadroom, eligibleAdvance)
        return Availability(facilityHeadroom, debtorHeadroom, eligibleAdvance, available)
    }
}
