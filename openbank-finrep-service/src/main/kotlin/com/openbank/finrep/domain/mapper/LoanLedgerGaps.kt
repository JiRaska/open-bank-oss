// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.ExposureQualityLine
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.CZK
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.ROW
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.gross
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.impairment
import com.openbank.finrep.domain.model.FinrepDataGap
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What the ledger says about the loan row of F 18.00 and F 19.00 (#9888). At month end the row is tied to
 * the ledger's own loan accounts, and a difference is a data gap with both amounts. On another date a gap
 * says they were not compared.
 */
internal object LoanLedgerGaps {
    private const val LOANS_RECEIVABLE = "1200"
    private const val INTEREST_RECEIVABLE = "1300"
    private const val LOAN_LOSS_ALLOWANCE = "1400"

    /** Cash, treasury placements, treasury loans, reverse repo and securities: no recorded credit quality. */
    private val OUTSIDE_LOAN_BOOK = setOf(
        "1001", "1002", "1100", "1101", "1102", "1103", "1110", "1111", "1112", "1113", "1510",
        "1500", "1501", "1520", "1521", "1600", "1601", "1610", "1611", "1630", "1631", "1640", "1641",
        "1650", "1651", "1660", "1661", "1680", "1681", "1685", "1686",
    )

    fun of(
        templateId: String,
        trialBalance: List<TrialBalanceLineDto>,
        lines: List<ExposureQualityLine>,
        asOf: LocalDate,
    ): List<FinrepDataGap> =
        comparison(templateId, trialBalance, lines, asOf) + notInTheFigures(templateId, trialBalance)

    private fun List<TrialBalanceLineDto>.czkNet(code: String): BigDecimal =
        filter { it.code == code && it.currency == CZK }.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.net) }

    private fun comparison(
        templateId: String,
        trialBalance: List<TrialBalanceLineDto>,
        lines: List<ExposureQualityLine>,
        asOf: LocalDate,
    ): List<FinrepDataGap> = buildList {
        if (!asOf.isMonthEnd()) {
            add(
                FinrepDataGap(
                    "LOAN_BALANCES_NOT_COMPARED_WITHIN_MONTH",
                    "$templateId/$ROW",
                    "The ledger states balances at month end only, and $asOf is not one. The assessed principal and " +
                        "the recorded credit loss were not compared with it.",
                ),
            )
            return@buildList
        }
        val ledgerPrincipal = trialBalance.czkNet(LOANS_RECEIVABLE)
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
        val ledgerAllowance = trialBalance.czkNet(LOAN_LOSS_ALLOWANCE)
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
    }

    private fun notInTheFigures(templateId: String, trialBalance: List<TrialBalanceLineDto>): List<FinrepDataGap> =
        buildList {
            val accruedInterest = trialBalance.czkNet(INTEREST_RECEIVABLE)
            if (accruedInterest.signum() != 0) {
                add(
                    FinrepDataGap(
                        "ACCRUED_INTEREST_NOT_CLASSIFIED",
                        "$templateId/$ROW: gross carrying amount columns",
                        "Accrued interest (GL $INTEREST_RECEIVABLE) belongs to the gross carrying amount, but the " +
                            "assessment records principal only. ${accruedInterest.toPlainString()} CZK is " +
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
                        "Cash, treasury loans and securities have no recorded past-due or impairment assessment. " +
                            "They are not in the figures and the totals r0180 and r0330 are not stated.",
                    ),
                )
            }
        }
}
