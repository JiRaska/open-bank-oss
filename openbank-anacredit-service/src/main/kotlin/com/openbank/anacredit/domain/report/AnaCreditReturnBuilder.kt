// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.domain.report

import com.openbank.anacredit.domain.eligibility.AnaCreditEligibilityPolicy
import com.openbank.anacredit.domain.eligibility.AnaCreditEligibilityPolicy.BELOW_THRESHOLD
import com.openbank.anacredit.domain.eligibility.Eligibility
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.CreditExposure
import com.openbank.anacredit.domain.model.InstrumentType
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.anacredit.domain.model.LoanExposureGap
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Builds the AnaCredit credit-dataset return for a reference date from raw credit exposures.
 *
 * The €25 000 threshold is a *per-debtor* test, so the builder first aggregates each debtor's total
 * EUR commitment, then applies [AnaCreditEligibilityPolicy] per instrument, maps the reportable ones
 * to dataset rows, and records an [ExclusionNote] for every instrument that is dropped.
 */
object AnaCreditReturnBuilder {

    /**
     * The return including the captured loan book. A captured loan replaces a registered exposure of the same
     * id. Unresolved loans are neither records nor exclusions; [AnaCreditReturn.loanCoverage] names them.
     */
    fun build(
        exposures: List<CreditExposure>,
        loans: LoanExposureCapture?,
        referenceDate: LocalDate,
    ): AnaCreditReturn {
        if (loans == null) return build(exposures, referenceDate)
        val captured = loans.exposures.map { it.loanId.toString() }.toSet()
        val resolved = loans.exposures.filter { it.gaps.isEmpty() }
        // Out of scope whatever the amounts are, so a household loan is excluded without needing them.
        val (households, reportable) = resolved.partition { it.debtorType == CounterpartyType.NATURAL_PERSON }
        // The threshold counts everything the debtor owes, so an unresolved loan must not lower the total.
        val (certain, uncertain) = loans.exposures.filter { it.gaps.isNotEmpty() }.partition(::commitmentIsCertain)
        val base = assess(
            exposures.filterNot { it.instrumentId in captured } + reportable.mapNotNull(::toCreditExposure),
            referenceDate,
            certain.map { it.debtorId.toString() to (it.commitmentEur ?: BigDecimal.ZERO) },
        )
        val uncertainDebtors = uncertain.map { it.debtorId.toString() }.toSet()
        val (undetermined, excluded) = base.exclusions.partition {
            it.reason == BELOW_THRESHOLD && it.debtorId in uncertainDebtors
        }
        val coverage = LoanCoverage.of(loans)
        return base.copy(
            exclusions = excluded + households.map {
                ExclusionNote(it.loanId.toString(), it.debtorId.toString(), "HOUSEHOLD_OUT_OF_SCOPE")
            },
            loanCoverage = coverage.copy(
                unresolved = coverage.unresolved + undetermined.map {
                    UnresolvedLoan(it.instrumentId, it.debtorId, setOf(LoanExposureGap.DEBTOR_COMMITMENT))
                },
            ),
        )
    }

    private fun commitmentIsCertain(loan: LoanExposure) =
        loan.commitmentEur != null && loan.gaps == setOf(LoanExposureGap.DEFAULT_STATUS)

    /** With no gap these are present; only a loan with nothing outstanding may lack the EUR value or the status. */
    private fun toCreditExposure(loan: LoanExposure): CreditExposure? {
        val outstanding = loan.outstandingPrincipal ?: return null
        return CreditExposure(
            instrumentId = loan.loanId.toString(),
            debtorId = loan.debtorId.toString(),
            debtorType = loan.debtorType ?: return null,
            instrumentType = InstrumentType.LOAN,
            currency = loan.currency,
            committedAmount = outstanding,
            drawnAmount = outstanding,
            committedAmountEur = loan.commitmentEur ?: BigDecimal.ZERO,
            arrearsAmount = loan.arrearsAmount ?: return null,
            defaulted = loan.defaulted ?: false,
            originationDate = loan.disbursedOn ?: return null,
        )
    }

    fun build(exposures: List<CreditExposure>, referenceDate: LocalDate): AnaCreditReturn =
        assess(exposures, referenceDate, emptyList())

    /** [unreported] are commitments in EUR that count towards the debtor's total without being in the return. */
    private fun assess(
        exposures: List<CreditExposure>,
        referenceDate: LocalDate,
        unreported: List<Pair<String, BigDecimal>>,
    ): AnaCreditReturn {
        val totalCommitmentByDebtor: Map<String, BigDecimal> =
            (exposures.map { it.debtorId to it.committedAmountEur } + unreported)
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, amounts) -> amounts.fold(BigDecimal.ZERO, BigDecimal::add) }

        val records = mutableListOf<AnaCreditCreditRecord>()
        val exclusions = mutableListOf<ExclusionNote>()

        for (exposure in exposures) {
            val debtorTotal = totalCommitmentByDebtor[exposure.debtorId] ?: BigDecimal.ZERO
            when (val decision = AnaCreditEligibilityPolicy.assess(exposure, debtorTotal)) {
                is Eligibility.Reportable -> records += AnaCreditMapper.toRecord(exposure, referenceDate)
                is Eligibility.Excluded ->
                    exclusions += ExclusionNote(exposure.instrumentId, exposure.debtorId, decision.reason)
            }
        }

        return AnaCreditReturn(referenceDate, records.toList(), exclusions.toList())
    }
}

/** Maps a reportable [CreditExposure] onto its AnaCredit credit/financial dataset row. */
object AnaCreditMapper {

    fun toRecord(exposure: CreditExposure, referenceDate: LocalDate): AnaCreditCreditRecord = AnaCreditCreditRecord(
        instrumentId = exposure.instrumentId,
        debtorId = exposure.debtorId,
        instrumentType = exposure.instrumentType,
        currency = exposure.currency,
        outstandingNominalAmount = exposure.drawnAmount,
        offBalanceSheetAmount = exposure.offBalanceSheetAmount,
        arrearsAmount = exposure.arrearsAmount,
        defaultStatus = if (exposure.defaulted) "DEFAULT" else "NOT_IN_DEFAULT",
        referenceDate = referenceDate,
    )
}
