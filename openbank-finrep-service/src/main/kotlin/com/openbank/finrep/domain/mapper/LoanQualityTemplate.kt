// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.ExposureQuality
import com.openbank.finrep.application.port.out.ExposureQualityLine
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.model.BalanceVerdict
import com.openbank.finrep.domain.model.FinrepCell
import com.openbank.finrep.domain.model.FinrepDataGap
import com.openbank.finrep.domain.model.FinrepTemplate
import com.openbank.finrep.domain.model.TrialBalanceAssurance
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What F 18.00 and F 19.00 share (#9888): one row, r0070 "Loans and advances", filled from the loan
 * book's recorded credit quality, and the checks that decide how far that row can be trusted.
 *
 * The figures come from lending, so they are tied to the ledger's own loan accounts for the same
 * date; a difference is a data gap with both amounts. Totals above r0070 (r0180, r0330) and the
 * sector rows below it are not stated, because no source holds what they need.
 */
internal object LoanQualityTemplate {
    const val ROW = "r0070"
    private const val CZK = "CZK"
    private const val COMPLETE = "COMPLETE"
    private const val LOANS_RECEIVABLE = "1200"
    private const val INTEREST_RECEIVABLE = "1300"
    private const val LOAN_LOSS_ALLOWANCE = "1400"

    /** Cash, treasury placements, treasury loans, reverse repo and securities: no recorded credit quality. */
    private val OUTSIDE_LOAN_BOOK = setOf(
        "1001", "1002", "1100", "1101", "1102", "1103", "1110", "1111", "1112", "1113", "1510",
        "1500", "1501", "1520", "1521", "1600", "1601", "1610", "1611", "1630", "1631", "1640", "1641",
        "1650", "1651", "1660", "1661", "1680", "1681", "1685", "1686",
    )

    fun render(
        templateId: String,
        snapshot: TrialBalanceSnapshot,
        lookup: ExposureQualityLookup,
        asOf: LocalDate,
        cells: (List<ExposureQualityLine>) -> List<FinrepCell>,
        templateGaps: (List<ExposureQualityLine>) -> List<FinrepDataGap>,
    ): FinrepTemplate {
        val quality = lookup.result
        val czk = quality?.lines.orEmpty().filter { it.currency == CZK }
        val gaps = FinrepCoverage.gapsFor(templateId, snapshot.lines) + if (quality == null) {
            listOf(
                FinrepDataGap("EXPOSURE_QUALITY_UNAVAILABLE", templateId, requireNotNull(lookup.unavailableReason)),
            )
        } else {
            sourceGaps(templateId, quality) + omittedFactGaps(templateId, quality) +
                ledgerGaps(templateId, snapshot.lines, czk) + templateGaps(czk)
        }
        val assessment = TrialBalanceAssurance.assess(snapshot)
        return FinrepTemplate(
            templateId = templateId,
            period = asOf,
            cells = if (quality == null) emptyList() else cells(czk),
            dataGaps = gaps,
            isBalanced = assessment.verdict == BalanceVerdict.AGREED_BALANCED,
            balanceVerdict = assessment.verdict,
        )
    }

    fun cell(column: String, value: BigDecimal) = FinrepCell(rowRef = ROW, colRef = column, value = value)

    fun List<ExposureQualityLine>.gross(): BigDecimal = sumBy { it.outstandingPrincipal }

    /** Accumulated impairment is reported as a negative amount in both templates. */
    fun List<ExposureQualityLine>.impairment(): BigDecimal = sumBy { it.expectedCreditLoss }.negate()

    fun List<ExposureQualityLine>.collateral(): BigDecimal = sumBy { it.collateralReceived }

    fun List<ExposureQualityLine>.guarantees(): BigDecimal = sumBy { it.guaranteesReceived }

    private fun List<ExposureQualityLine>.sumBy(amount: (ExposureQualityLine) -> BigDecimal): BigDecimal =
        fold(BigDecimal.ZERO) { acc, line -> acc.add(amount(line)) }

    private fun sourceGaps(templateId: String, quality: ExposureQuality): List<FinrepDataGap> = buildList {
        if (quality.cycleStatus != COMPLETE) {
            add(
                FinrepDataGap(
                    "PROVISIONING_CYCLE_NOT_COMPLETE",
                    "$templateId/$ROW",
                    "Lending's provisioning cycle for the report date is ${quality.cycleStatus ?: "not recorded"}, " +
                        "so the recorded assessments may not cover the whole book.",
                ),
            )
        }
        if (quality.unassessedLoans > 0) {
            add(
                FinrepDataGap(
                    "LOANS_WITHOUT_ASSESSMENT",
                    "$templateId/$ROW",
                    "${quality.unassessedLoans} loan(s) on the book have no assessment for the report date and " +
                        "are not in the figures.",
                ),
            )
        }
        if (quality.lines.any { it.demonstrationModel }) {
            add(
                FinrepDataGap(
                    "DEMONSTRATION_RISK_MODEL",
                    "$templateId/$ROW: impairment and collateral columns",
                    "Expected credit losses were computed with demonstration risk parameters, not a calibrated model.",
                ),
            )
        }
        val foreign = quality.lines.map { it.currency }.filter { it != CZK }.distinct().sorted()
        if (foreign.isNotEmpty()) {
            add(
                FinrepDataGap(
                    "FOREIGN_CURRENCY_LOANS_NOT_CONVERTED",
                    "$templateId/$ROW: ${foreign.joinToString()}",
                    "Loans in these currencies are left out: no verified CZK conversion exists for them.",
                ),
            )
        }
        add(
            FinrepDataGap(
                "COUNTERPARTY_SECTOR_NOT_HELD",
                "$templateId/r0080-r0170",
                "Lending records no counterparty sector, purpose or property type for a loan, so the sector rows " +
                    "cannot be stated.",
            ),
        )
    }

    /** Facts lending holds but could not put into a line; it sends a count of the loans instead. */
    private fun omittedFactGaps(templateId: String, quality: ExposureQuality): List<FinrepDataGap> = buildList {
        if (quality.loansWithForeignCurrencySecurity > 0) {
            add(
                FinrepDataGap(
                    "FOREIGN_CURRENCY_SECURITY_NOT_CONVERTED",
                    "$templateId/$ROW: collateral and guarantee columns",
                    "${quality.loansWithForeignCurrencySecurity} loan(s) have approved collateral or guarantees in " +
                        "another currency. It is left out: no verified conversion exists for it.",
                ),
            )
        }
        if (quality.reschedulesWithoutMeasure > 0) {
            add(
                FinrepDataGap(
                    "FORBEARANCE_MEASURE_NOT_RECORDED",
                    "$templateId/$ROW",
                    "${quality.reschedulesWithoutMeasure} rescheduled loan(s) have no recorded forbearance measure " +
                        "and are not counted as forborne.",
                ),
            )
        }
    }

    private fun ledgerGaps(
        templateId: String,
        trialBalance: List<TrialBalanceLineDto>,
        lines: List<ExposureQualityLine>,
    ): List<FinrepDataGap> = buildList {
        fun czkNet(code: String) = trialBalance.filter { it.code == code && it.currency == CZK }
            .fold(BigDecimal.ZERO) { acc, line -> acc.add(line.net) }

        val ledgerPrincipal = czkNet(LOANS_RECEIVABLE)
        if (ledgerPrincipal.compareTo(lines.gross()) != 0) {
            add(
                FinrepDataGap(
                    "LOAN_BOOK_NOT_TIED_TO_LEDGER",
                    "$templateId/$ROW",
                    "Assessed principal ${lines.gross().toPlainString()} CZK differs from the ledger's loans " +
                        "receivable (GL $LOANS_RECEIVABLE) ${ledgerPrincipal.toPlainString()} CZK.",
                ),
            )
        }
        val ledgerAllowance = czkNet(LOAN_LOSS_ALLOWANCE)
        if (ledgerAllowance.compareTo(lines.impairment()) != 0) {
            add(
                FinrepDataGap(
                    "LOAN_ALLOWANCE_NOT_TIED_TO_LEDGER",
                    "$templateId/$ROW: impairment columns",
                    "Recorded credit loss ${lines.impairment().toPlainString()} CZK differs from the ledger's " +
                        "allowance (GL $LOAN_LOSS_ALLOWANCE) ${ledgerAllowance.toPlainString()} CZK.",
                ),
            )
        }
        if (czkNet(INTEREST_RECEIVABLE).signum() != 0) {
            add(
                FinrepDataGap(
                    "ACCRUED_INTEREST_NOT_CLASSIFIED",
                    "$templateId/$ROW: gross carrying amount columns",
                    "Accrued interest (GL $INTEREST_RECEIVABLE) belongs to the gross carrying amount, but the " +
                        "assessment records principal only. ${czkNet(INTEREST_RECEIVABLE).toPlainString()} CZK is " +
                        "not in the figures.",
                ),
            )
        }
        val outside = trialBalance.filter { it.code in OUTSIDE_LOAN_BOOK && it.net.signum() != 0 }
            .map { it.code }.distinct().sorted()
        if (outside.isNotEmpty()) {
            add(
                FinrepDataGap(
                    "TREASURY_EXPOSURES_NOT_ASSESSED",
                    "$templateId: GL ${outside.joinToString()}",
                    "Cash, treasury loans and securities have no recorded past-due or impairment assessment. They " +
                        "are not in the figures and the totals r0180 and r0330 are not stated.",
                ),
            )
        }
    }
}
