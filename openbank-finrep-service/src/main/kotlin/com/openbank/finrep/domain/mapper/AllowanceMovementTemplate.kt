// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.model.BalanceVerdict
import com.openbank.finrep.domain.model.FinrepCell
import com.openbank.finrep.domain.model.FinrepDataGap
import com.openbank.finrep.domain.model.FinrepTemplate
import com.openbank.finrep.domain.model.TrialBalanceAssurance
import java.time.LocalDate

/**
 * What F 12.01 and F 12.02 share (#9889): the loan book's recorded allowance movements from 1 January
 * to the report date, and the gaps that say how far they can be trusted. Both are cumulative from the
 * start of the financial year, like F 02.00.
 */
internal object AllowanceMovementTemplate {
    const val CZK = "CZK"
    private const val COMPLETE = "COMPLETE"

    fun render(
        templateId: String,
        snapshots: List<TrialBalanceSnapshot>,
        lookup: AllowanceMovementLookup,
        asOf: LocalDate,
        cells: (AllowanceMovements) -> List<FinrepCell>,
        templateGaps: (AllowanceMovements) -> List<FinrepDataGap>,
    ): FinrepTemplate {
        val movements = lookup.result
        val gaps = snapshots.flatMap { FinrepCoverage.gapsFor(templateId, it.lines) }.distinct() +
            if (movements == null) {
                listOf(
                    FinrepDataGap(
                        "ALLOWANCE_MOVEMENTS_UNAVAILABLE",
                        templateId,
                        requireNotNull(lookup.unavailableReason),
                    ),
                )
            } else {
                sourceGaps(templateId, movements) + templateGaps(movements)
            }
        val verdicts = snapshots.map { TrialBalanceAssurance.assess(it).verdict }
        val verdict = verdicts.firstOrNull { it != BalanceVerdict.AGREED_BALANCED } ?: BalanceVerdict.AGREED_BALANCED
        return FinrepTemplate(
            templateId = templateId,
            period = asOf,
            cells = movements?.let(cells).orEmpty(),
            dataGaps = gaps,
            isBalanced = verdict == BalanceVerdict.AGREED_BALANCED,
            balanceVerdict = verdict,
        )
    }

    /** Each template treats a loan without an assessment for the report date differently, so it says how. */
    fun unassessedGap(templateId: String, movements: AllowanceMovements, treatment: String): FinrepDataGap? =
        if (movements.unassessedLoans == 0L) {
            null
        } else {
            FinrepDataGap(
                "LOANS_WITHOUT_ASSESSMENT",
                templateId,
                "${movements.unassessedLoans} loan(s) on the book have no assessment for the report date. $treatment",
            )
        }

    private fun sourceGaps(templateId: String, movements: AllowanceMovements): List<FinrepDataGap> = buildList {
        fun gap(code: String, reason: String) = add(FinrepDataGap(code, templateId, reason))

        if (movements.cycleStatus != COMPLETE) {
            gap(
                "PROVISIONING_CYCLE_NOT_COMPLETE",
                "Lending's provisioning cycle for the report date is ${movements.cycleStatus ?: "not recorded"}, so " +
                    "the recorded assessments may not cover the whole book.",
            )
        }
        if (movements.loansOnDemonstrationModel > 0) {
            gap(
                "DEMONSTRATION_RISK_MODEL",
                "The allowance of ${movements.loansOnDemonstrationModel} loan(s) was computed with demonstration " +
                    "risk parameters, not a calibrated model.",
            )
        }
        val foreign = (movements.lines.map { it.currency } + movements.transfers.map { it.currency })
            .filter { it != CZK }.distinct().sorted()
        if (foreign.isNotEmpty()) {
            gap(
                "FOREIGN_CURRENCY_LOANS_NOT_CONVERTED",
                "Loans in ${foreign.joinToString()} are left out: no verified CZK conversion exists for them.",
            )
        }
        gap(
            "CREDIT_IMPAIRED_AT_ORIGINATION_NOT_HELD",
            "Lending does not record whether a loan was already credit-impaired when it was granted or bought, so " +
                "such a loan is in its ordinary stage.",
        )
        gap(
            "DEBT_SECURITIES_AND_COMMITMENTS_NOT_ASSESSED",
            "No service records a loss allowance for debt securities, treasury loans, loan commitments or " +
                "guarantees given. Their rows and the totals that include them are not stated.",
        )
    }
}
