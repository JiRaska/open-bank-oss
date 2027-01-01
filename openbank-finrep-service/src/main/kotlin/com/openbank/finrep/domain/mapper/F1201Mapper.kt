// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.AllowanceMovementLine
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.mapper.AllowanceMovementTemplate.CZK
import com.openbank.finrep.domain.model.FinrepCell
import com.openbank.finrep.domain.model.FinrepDataGap
import com.openbank.finrep.domain.model.FinrepTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

/**
 * FINREP F 12.01 (table F_12.01.a), movements in the allowance for credit losses (#9889): the "Loans
 * and advances" row of each IFRS 9 stage. The template reports an allowance as a negative amount, so
 * every cell is the recorded amount with its sign turned: an increase is negative, a release positive.
 *
 * Closing balance and net movement are compared with the ledger's allowance accounts in every
 * currency. A difference is a data gap with both amounts; the cells keep what lending recorded. The
 * ledger states balances at month end only, so on any other date just the net movement is compared.
 */
object F1201Mapper {
    private const val TEMPLATE = "F12.01"

    private val ROWS = mapOf(LoanStage.STAGE_1 to "r0080", LoanStage.STAGE_2 to "r0250", LoanStage.STAGE_3 to "r0430")

    private val COLUMNS: Map<String, (AllowanceMovementLine) -> BigDecimal> = linkedMapOf(
        "c0010" to AllowanceMovementLine::opening,
        "c0020" to AllowanceMovementLine::origination,
        "c0030" to AllowanceMovementLine::derecognition,
        "c0040" to AllowanceMovementLine::creditRiskChange,
        "c0080" to AllowanceMovementLine::writeOff,
        "c0090" to AllowanceMovementLine::firstAssessment,
        "c0100" to AllowanceMovementLine::closing,
    )

    /** Loan loss allowance, one GL account per currency. */
    private val ALLOWANCE_ACCOUNTS = mapOf("CZK" to "1400", "EUR" to "1401", "USD" to "1402", "GBP" to "1403")

    /**
     * [closing] is the ledger balance at the end of the month of [asOf]; [yearToDate] its movements from
     * 1 January to [asOf], needed only when there are [movements] to compare them with.
     */
    fun map(
        closing: TrialBalanceSnapshot,
        yearToDate: TrialBalanceSnapshot?,
        movements: AllowanceMovementLookup,
        asOf: LocalDate,
    ): FinrepTemplate = AllowanceMovementTemplate.render(
        TEMPLATE,
        listOfNotNull(closing, yearToDate),
        movements,
        asOf,
        ::cells,
    ) { notHeldGaps(it) + comparisonGaps(it, asOf) + ledgerGaps(it, closing, requireNotNull(yearToDate), asOf) }

    private fun cells(movements: AllowanceMovements): List<FinrepCell> = ROWS.flatMap { (stage, row) ->
        val lines = movements.lines.filter { it.currency == CZK && it.stage == stage }
        COLUMNS.map { (column, amount) -> FinrepCell(rowRef = row, colRef = column, value = lines.reported(amount)) }
    }

    private fun List<AllowanceMovementLine>.reported(amount: (AllowanceMovementLine) -> BigDecimal): BigDecimal =
        fold(BigDecimal.ZERO) { acc, line -> acc.subtract(amount(line)) }

    private fun notHeldGaps(movements: AllowanceMovements): List<FinrepDataGap> = buildList {
        fun gap(code: String, columns: String, reason: String) = add(FinrepDataGap(code, "$TEMPLATE: $columns", reason))

        gap(
            "MODIFICATION_EFFECT_NOT_SEPARATED",
            "c0050",
            "Lending does not record the effect of a change of terms on the allowance. ${movements.loansModified} " +
                "loan(s) were modified in the period; the effect is in c0040.",
        )
        gap(
            "MODEL_CHANGE_EFFECT_NOT_SEPARATED",
            "c0070",
            "Lending does not record the effect of a change of the estimation method. " +
                "${movements.loansWithModelChange} loan(s) changed risk model in the period; the effect is in c0040.",
        )
        gap(
            "RECOVERIES_AND_DIRECT_WRITE_OFFS_NOT_RECORDED",
            "c0110, c0120, c0125",
            "Lending records neither recoveries of amounts written off, nor write-offs taken directly to profit or " +
                "loss, nor gains and losses on derecognition by stage.",
        )
        gap(
            "COUNTERPARTY_SECTOR_NOT_HELD",
            "sector rows",
            "Lending records no counterparty sector for a loan, so the sector rows cannot be stated.",
        )
        gap(
            "ASSESSMENT_METHOD_NOT_HELD",
            "collective and individual rows",
            "Lending does not record whether an allowance was measured collectively or individually.",
        )
        if (movements.lines.any { it.firstAssessment.signum() != 0 }) {
            gap(
                "FIRST_ASSESSMENT_IN_OTHER_ADJUSTMENTS",
                "c0090",
                "Some loans granted before the period had no recorded allowance at its start. Their first allowance " +
                    "is reported as another adjustment, not as origination.",
            )
        }
        if (movements.endedLoansWithoutRelease > 0) {
            gap(
                "ENDED_LOANS_WITHOUT_RELEASE",
                "c0030, c0080, c0100",
                "${movements.endedLoansWithoutRelease} ended loan(s) have no recorded release of their allowance. It " +
                    "is still in the closing balance.",
            )
        }
    }

    private fun LocalDate.isMonthEnd() = this == YearMonth.from(this).atEndOfMonth()

    /** What the comparison with the ledger cannot show. */
    private fun comparisonGaps(movements: AllowanceMovements, asOf: LocalDate): List<FinrepDataGap> = listOfNotNull(
        AllowanceMovementTemplate.unassessedGap(
            TEMPLATE,
            movements,
            "Their latest earlier allowance is used, and a loan never assessed is not in the figures.",
        ),
        FinrepDataGap(
            "ALLOWANCE_STAGES_NOT_COMPARABLE_WITH_LEDGER",
            "$TEMPLATE: r0080, r0250, r0430",
            "The ledger keeps no impairment stage, so it is compared with the sum of the stages. Errors that " +
                "offset each other between stages of one currency are not visible.",
        ),
        FinrepDataGap(
            "ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH",
            "$TEMPLATE: c0100",
            "The ledger states balances at month end only, and $asOf is not one. The closing allowance was not " +
                "compared; the net movement since 1 January was.",
        ).takeUnless { asOf.isMonthEnd() },
    )

    private fun ledgerGaps(
        movements: AllowanceMovements,
        closing: TrialBalanceSnapshot,
        yearToDate: TrialBalanceSnapshot,
        asOf: LocalDate,
    ): List<FinrepDataGap> {
        val currencies = (movements.lines.map { it.currency } + closing.allowance().keys + yearToDate.allowance().keys)
            .distinct().sorted()
        return currencies.flatMap { currency ->
            val lines = movements.lines.filter { it.currency == currency }
            listOfNotNull(
                difference(
                    "ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER",
                    "closing allowance",
                    currency,
                    recorded = lines.reported { it.closing },
                    booked = closing.allowance()[currency],
                ).takeIf { asOf.isMonthEnd() },
                difference(
                    "ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER",
                    "net movement from ${movements.from} to ${movements.to}",
                    currency,
                    recorded = lines.reported { it.closing.subtract(it.opening) },
                    booked = yearToDate.allowance()[currency],
                ),
            )
        }
    }

    /** The ledger's `net` is debit minus credit, so an allowance is negative there too. */
    private fun TrialBalanceSnapshot.allowance(): Map<String, BigDecimal> =
        lines.filter { it.code in ALLOWANCE_ACCOUNTS.values }
            .groupBy { it.currency }
            .mapValues { (_, lines) -> lines.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.net) } }

    private fun difference(
        code: String,
        subject: String,
        currency: String,
        recorded: BigDecimal,
        booked: BigDecimal?,
    ): FinrepDataGap? {
        val ledger = booked ?: BigDecimal.ZERO
        if (ledger.compareTo(recorded) == 0) return null
        val account = ALLOWANCE_ACCOUNTS[currency]?.let { "GL $it" } ?: "no allowance account"
        return FinrepDataGap(
            code,
            "$TEMPLATE: $account $currency",
            "Lending's $subject ${recorded.toPlainString()} $currency differs from the ledger's ($account) " +
                "${ledger.toPlainString()} $currency by ${recorded.subtract(ledger).toPlainString()} $currency. " +
                "Lending can date a backfilled, released or voided allowance on another day than the ledger, and a " +
                "posting may still be undelivered.",
        )
    }
}
