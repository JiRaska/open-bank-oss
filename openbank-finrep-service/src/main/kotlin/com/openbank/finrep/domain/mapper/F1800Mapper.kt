// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.ExposureQualityLine
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.cell
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.collateral
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.gross
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.guarantees
import com.openbank.finrep.domain.mapper.LoanQualityTemplate.impairment
import com.openbank.finrep.domain.model.FinrepCell
import com.openbank.finrep.domain.model.FinrepDataGap
import com.openbank.finrep.domain.model.FinrepTemplate
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * FINREP F 18.00, performing and non-performing exposures (#9888). Non-performing is lending's
 * recorded stage 3; this mapper only sorts the recorded days past due into the template's bands.
 * Year bands end on calendar anniversaries, so a leap day does not move a loan into the next band.
 */
object F1800Mapper {
    private const val TEMPLATE = "F18.00"
    private const val DAYS_30 = 30
    private const val DAYS_90 = 90
    private const val DAYS_180 = 180
    private const val FIVE_YEARS = 5L
    private const val SEVEN_YEARS = 7L

    /** A past-due band with its gross and impairment columns. */
    private data class Band(val days: IntRange, val gross: String, val impairment: String)

    private fun nonPerformingBands(asOf: LocalDate): List<Band> {
        fun years(count: Long) = ChronoUnit.DAYS.between(asOf.minusYears(count), asOf).toInt()
        val one = years(1)
        val two = years(2)
        val five = years(FIVE_YEARS)
        val seven = years(SEVEN_YEARS)
        return listOf(
            Band(0..DAYS_90, "c0070", "c0160"),
            Band(DAYS_90 + 1..DAYS_180, "c0080", "c0170"),
            Band(DAYS_180 + 1..one, "c0090", "c0180"),
            Band(one + 1..two, "c0101", "c0191"),
            Band(two + 1..five, "c0102", "c0192"),
            Band(five + 1..seven, "c0106", "c0196"),
            Band(seven + 1..Int.MAX_VALUE, "c0107", "c0197"),
        )
    }

    fun map(snapshot: TrialBalanceSnapshot, quality: ExposureQualityLookup, asOf: LocalDate): FinrepTemplate =
        LoanQualityTemplate.render(TEMPLATE, snapshot, quality, asOf, { cells(it, asOf) }, ::gaps)

    private fun cells(lines: List<ExposureQualityLine>, asOf: LocalDate): List<FinrepCell> {
        val bands = nonPerformingBands(asOf)
        val (nonPerforming, performing) = lines.partition { it.nonPerforming }
        val stage1 = performing.filter { it.stage == LoanStage.STAGE_1 }
        val stage2 = performing.filter { it.stage == LoanStage.STAGE_2 }
        val pastDueOver30 = performing.filter { it.daysPastDue in DAYS_30 + 1..DAYS_90 }
        fun inBand(band: Band) = nonPerforming.filter { it.daysPastDue in band.days }
        return listOf(
            cell("c0010", lines.gross()),
            cell("c0020", performing.gross()),
            cell("c0030", performing.filter { it.daysPastDue <= DAYS_30 }.gross()),
            cell("c0055", pastDueOver30.gross()),
            cell("c0056", stage1.gross()),
            cell("c0057", stage2.gross()),
            cell("c0060", nonPerforming.gross()),
        ) + bands.map { cell(it.gross, inBand(it).gross()) } + listOf(
            cell("c0110", nonPerforming.gross()),
            cell("c0121", nonPerforming.gross()),
            cell("c0130", lines.impairment()),
            cell("c0140", performing.impairment()),
            cell("c0910", pastDueOver30.impairment()),
            cell("c0141", stage1.impairment()),
            cell("c0142", stage2.impairment()),
            cell("c0150", nonPerforming.impairment()),
        ) + bands.map { cell(it.impairment, inBand(it).impairment()) } + listOf(
            cell("c0951", nonPerforming.impairment()),
            cell("c0201", performing.collateral()),
            cell("c0200", nonPerforming.collateral()),
            cell("c0205", performing.guarantees()),
            cell("c0210", nonPerforming.guarantees()),
        )
    }

    private fun gaps(lines: List<ExposureQualityLine>): List<FinrepDataGap> = buildList {
        add(
            FinrepDataGap(
                "CREDIT_IMPAIRED_AT_ORIGINATION_NOT_HELD",
                "$TEMPLATE/${LoanQualityTemplate.ROW}: c0058, c0143, c0900, c0952",
                "Lending does not record whether a loan was credit-impaired when purchased or originated.",
            ),
        )
        if (lines.any { !it.nonPerforming && it.daysPastDue > DAYS_90 }) {
            add(
                FinrepDataGap(
                    "PERFORMING_OVER_90_DAYS",
                    "$TEMPLATE/${LoanQualityTemplate.ROW}: c0020, c0030, c0055",
                    "A loan more than 90 days past due is recorded as performing. The template has no band for it.",
                ),
            )
        }
    }
}
