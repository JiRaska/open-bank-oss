// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.application.port.out.LoanStage.STAGE_1
import com.openbank.finrep.application.port.out.LoanStage.STAGE_2
import com.openbank.finrep.application.port.out.LoanStage.STAGE_3
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.mapper.AllowanceMovementTemplate.CZK
import com.openbank.finrep.domain.model.FinrepCell
import com.openbank.finrep.domain.model.FinrepDataGap
import com.openbank.finrep.domain.model.FinrepTemplate
import java.math.BigDecimal
import java.time.LocalDate

/**
 * FINREP F 12.02, transfers between impairment stages (#9889), row r0070 "Loans and advances". Each
 * loan is counted once, by its stage at the start of the period (or when first assessed) and its stage
 * at the end. The amounts are gross and positive. Lending lists only loans assessed on the report date,
 * so without a provisioning cycle for it an empty answer is unknown, not zero, and no cell is stated.
 */
object F1202Mapper {
    private const val TEMPLATE = "F12.02"
    private const val ROW = "r0070"

    private val COLUMNS: Map<String, Pair<LoanStage, LoanStage>> = linkedMapOf(
        "c0010" to (STAGE_1 to STAGE_2),
        "c0020" to (STAGE_2 to STAGE_1),
        "c0030" to (STAGE_2 to STAGE_3),
        "c0040" to (STAGE_3 to STAGE_2),
        "c0050" to (STAGE_1 to STAGE_3),
        "c0060" to (STAGE_3 to STAGE_1),
    )

    fun map(closing: TrialBalanceSnapshot, movements: AllowanceMovementLookup, asOf: LocalDate): FinrepTemplate =
        AllowanceMovementTemplate.render(TEMPLATE, listOf(closing), movements, asOf, ::cells, ::gaps)

    private fun cells(movements: AllowanceMovements): List<FinrepCell> {
        if (movements.cycleStatus == null) return emptyList()
        return COLUMNS.map { (column, stages) ->
            val (from, to) = stages
            val moved = movements.transfers.filter { it.currency == CZK && it.fromStage == from && it.toStage == to }
            val principal = moved.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.outstandingPrincipal) }
            FinrepCell(rowRef = ROW, colRef = column, value = principal)
        }
    }

    private fun gaps(movements: AllowanceMovements): List<FinrepDataGap> = listOfNotNull(
        FinrepDataGap(
            "STAGE_TRANSFERS_NOT_KNOWN",
            "$TEMPLATE/$ROW",
            "Lending recorded no provisioning cycle for the report date, so no transfer is known and no amount is " +
                "stated.",
        ).takeIf { movements.cycleStatus == null },
        AllowanceMovementTemplate.unassessedGap(
            TEMPLATE,
            movements,
            "They are not in the figures, even if they changed stage in the period.",
        ),
    ) + GAPS

    private val GAPS = listOf(
        FinrepDataGap(
            "ACCRUED_INTEREST_NOT_CLASSIFIED",
            "$TEMPLATE/$ROW",
            "Accrued interest belongs to the gross carrying amount, but the assessment records principal only.",
        ),
        FinrepDataGap(
            "STAGE_TRANSFERS_NOT_COMPARABLE_WITH_LEDGER",
            "$TEMPLATE/$ROW",
            "The ledger keeps no impairment stage, so the transferred principal cannot be compared with it.",
        ),
        FinrepDataGap(
            "COUNTERPARTY_SECTOR_NOT_HELD",
            "$TEMPLATE: sector rows",
            "Lending records no counterparty sector for a loan, so the sector rows cannot be stated.",
        ),
    )
}
