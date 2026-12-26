// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.ExposureQualityLine
import com.openbank.finrep.application.port.out.ExposureQualityLookup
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

/**
 * FINREP F 19.00, forborne exposures (#9888). A loan is forborne when lending recorded a granted
 * measure on or before the report date. The only measure lending can grant is a change of terms, so
 * every forborne amount is in the "modifications" columns; refinancing is a stated gap.
 */
object F1900Mapper {
    private const val TEMPLATE = "F19.00"
    private const val SCOPE = "$TEMPLATE/${LoanQualityTemplate.ROW}"

    fun map(snapshot: TrialBalanceSnapshot, quality: ExposureQualityLookup, asOf: LocalDate): FinrepTemplate =
        LoanQualityTemplate.render(TEMPLATE, snapshot, quality, asOf, ::cells, ::gaps)

    private fun cells(lines: List<ExposureQualityLine>): List<FinrepCell> {
        val forborne = lines.filter { it.forborne }
        val (nonPerforming, performing) = forborne.partition { it.nonPerforming }
        fun List<ExposureQualityLine>.formerlyNonPerforming() = filter { it.nonPerformingBeforeForbearance == true }
        return listOf(
            cell("c0010", forborne.gross()),
            cell("c0020", performing.gross()),
            cell("c0030", performing.gross()),
            cell("c0050", performing.filter(::reclassifiedFromNonPerforming).gross()),
            cell("c0060", nonPerforming.gross()),
            cell("c0070", nonPerforming.gross()),
            cell("c0090", nonPerforming.gross()),
            cell("c0100", nonPerforming.gross()),
            cell("c0110", nonPerforming.formerlyNonPerforming().gross()),
            cell("c0120", forborne.impairment()),
            cell("c0130", performing.impairment()),
            cell("c0140", nonPerforming.impairment()),
            cell("c0150", nonPerforming.impairment()),
            cell("c0170", forborne.collateral()),
            cell("c0175", nonPerforming.collateral()),
            cell("c0180", forborne.guarantees()),
            cell("c0185", nonPerforming.guarantees()),
        )
    }

    /** Performing now, but in stage 3 when a measure was granted or on a day after it. */
    private fun reclassifiedFromNonPerforming(line: ExposureQualityLine) =
        line.nonPerformingBeforeForbearance == true || line.nonPerformingSinceForbearance

    private fun gaps(lines: List<ExposureQualityLine>): List<FinrepDataGap> = buildList {
        val forborne = lines.filter { it.forborne }
        add(
            FinrepDataGap(
                "REFINANCING_NOT_RECORDED",
                "$SCOPE: c0040, c0080, c0160",
                "Lending has no refinancing measure. A new loan that repays a troubled one is not recognised as " +
                    "forbearance.",
            ),
        )
        if (forborne.isNotEmpty()) {
            add(
                FinrepDataGap(
                    "FORBEARANCE_EXIT_RULE_NOT_HELD",
                    "$SCOPE: c0010, c0020, c0050, c0060",
                    "Lending applies neither the one-year cure period nor the two-year probation period (CRR " +
                        "Art. 47a). A forborne loan stays forborne, and one can return to performing too early.",
                ),
            )
        }
        if (forborne.any { it.nonPerformingBeforeForbearance == null }) {
            add(
                FinrepDataGap(
                    "STATUS_BEFORE_FORBEARANCE_UNKNOWN",
                    "$SCOPE: c0050, c0110",
                    "Some measures were granted to loans with no recorded assessment at that time. They are not in " +
                        "these two columns.",
                ),
            )
        }
    }
}
