// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.AllowanceMovementLine
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.application.port.out.LoanStage.STAGE_1
import com.openbank.finrep.application.port.out.LoanStage.STAGE_2
import com.openbank.finrep.application.port.out.LoanStage.STAGE_3
import com.openbank.finrep.application.port.out.StageTransferLine
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.model.BalanceVerdict
import com.openbank.finrep.domain.model.FinrepTemplate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class AllowanceMovementMappersTest {
    private val from = LocalDate.of(2026, 1, 1)
    private val asOf = LocalDate.of(2026, 9, 30)

    /** Six amounts in the order of the lending answer; the closing balance follows from them. */
    private fun line(stage: LoanStage, vararg amounts: Int, currency: String = "CZK") = AllowanceMovementLine(
        currency = currency,
        stage = stage,
        opening = amounts[0].toBigDecimal(),
        origination = amounts[1].toBigDecimal(),
        firstAssessment = amounts[2].toBigDecimal(),
        creditRiskChange = amounts[3].toBigDecimal(),
        derecognition = amounts[4].toBigDecimal(),
        writeOff = amounts[5].toBigDecimal(),
        closing = amounts.sum().toBigDecimal(),
    )

    private val book = arrayOf(
        line(STAGE_1, 100, 20, 3, -40, -5, 0),
        line(STAGE_2, 50, 7, 0, 30, -6, 0),
        line(STAGE_3, 200, 0, 0, 90, -10, -80),
    )
    private val closing = 78 + 81 + 200
    private val net = closing - 350

    private fun movements(
        vararg lines: AllowanceMovementLine,
        transfers: List<StageTransferLine> = emptyList(),
        status: String? = "COMPLETE",
        unassessed: Long = 0,
        ended: Long = 0,
        demo: Long = 0,
    ) = AllowanceMovementLookup.found(
        AllowanceMovements(from, asOf, status, unassessed, ended, 2, 1, demo, lines.toList(), transfers),
    )

    private fun allowance(net: Int, code: String = "1400", currency: String = "CZK") =
        TrialBalanceLineDto(code, "ASSET", net.toBigDecimal(), currency)

    /** Balanced per currency, so that only the comparison under test can object. */
    private fun ledger(vararg lines: TrialBalanceLineDto) = TrialBalanceSnapshot(
        lines.toList() + lines.map { TrialBalanceLineDto("3000", "EQUITY", it.net.negate(), it.currency) },
        ledgerReportsBalanced = true,
    )

    private val noAllowance = ledger(allowance(500, code = "1200"))

    private fun FinrepTemplate.at(row: String, column: String): Int =
        cells.single { it.rowRef == row && it.colRef == column }.value.intValueExact()

    private fun FinrepTemplate.gapCodes() = dataGaps.map { it.code }

    private val alwaysMissing = arrayOf(
        "CREDIT_IMPAIRED_AT_ORIGINATION_NOT_HELD",
        "DEBT_SECURITIES_AND_COMMITMENTS_NOT_ASSESSED",
        "MODIFICATION_EFFECT_NOT_SEPARATED",
        "MODEL_CHANGE_EFFECT_NOT_SEPARATED",
        "RECOVERIES_AND_DIRECT_WRITE_OFFS_NOT_RECORDED",
        "COUNTERPARTY_SECTOR_NOT_HELD",
        "ASSESSMENT_METHOD_NOT_HELD",
        "ALLOWANCE_STAGES_NOT_COMPARABLE_WITH_LEDGER",
    )

    @Test
    fun `F12_01 turns every sign and keeps stages and causes apart`() {
        val template = F1201Mapper.map(ledger(allowance(-closing)), ledger(allowance(-net)), movements(*book), asOf)

        val columns = listOf("c0010", "c0020", "c0030", "c0040", "c0080", "c0090", "c0100")
        val expected = mapOf(
            "r0080" to listOf(-100, -20, 5, 40, 0, -3, -78),
            "r0250" to listOf(-50, -7, 6, -30, 0, 0, -81),
            "r0430" to listOf(-200, 0, 10, -90, 80, 0, -200),
        )
        for ((row, values) in expected) {
            assertThat(columns.map { template.at(row, it) }).describedAs(row).isEqualTo(values)
            assertThat(values.dropLast(1).sum()).describedAs("$row adds up").isEqualTo(values.last())
        }
        assertThat(template.cells).hasSize(21)
        assertThat(template.isBalanced).isTrue()
        assertThat(template.gapCodes())
            .containsExactlyInAnyOrder(*alwaysMissing, "FIRST_ASSESSMENT_IN_OTHER_ADJUSTMENTS")
    }

    @Test
    fun `a book without an allowance is zero and tied`() {
        val template = F1201Mapper.map(noAllowance, noAllowance, movements(), asOf)

        assertThat(template.cells).hasSize(21).allMatch { it.value.signum() == 0 }
        assertThat(template.gapCodes()).containsExactlyInAnyOrder(*alwaysMissing)
    }

    @Test
    fun `a closing balance or a movement the ledger does not have is reported with both amounts`() {
        val tied = ledger(allowance(-closing)) to ledger(allowance(-net))
        val wrongClosing = F1201Mapper.map(ledger(allowance(-closing - 1)), tied.second, movements(*book), asOf)
        val wrongMovement = F1201Mapper.map(tied.first, ledger(allowance(-net - 4)), movements(*book), asOf)

        assertThat(wrongClosing.gapCodes()).contains("ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER")
            .doesNotContain("ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER")
        assertThat(wrongMovement.gapCodes()).contains("ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER")
            .doesNotContain("ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER")
        val gap = wrongMovement.dataGaps.single { it.code == "ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER" }
        assertThat(gap.affectedScope).isEqualTo("F12.01: GL 1400 CZK")
        assertThat(gap.reason).contains("2026-01-01 to 2026-09-30", "-9 CZK", "-13 CZK", "by 4 CZK")
        assertThat(wrongMovement.at("r0080", "c0100")).describedAs("lending's figure stays").isEqualTo(-78)
    }

    @Test
    fun `every currency is compared with its own account and only CZK is reported`() {
        val euro = line(STAGE_1, 10, 0, 0, 5, 0, 0, currency = "EUR")
        fun map(vararg closing: TrialBalanceLineDto) = F1201Mapper.map(
            ledger(*closing),
            ledger(allowance(-net), allowance(-5, "1401", "EUR")),
            movements(*book, euro),
            asOf,
        )

        val tied = map(allowance(-closing), allowance(-15, "1401", "EUR"))
        assertThat(tied.gapCodes()).contains("FOREIGN_CURRENCY_LOANS_NOT_CONVERTED")
            .noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
        assertThat(tied.at("r0080", "c0010")).isEqualTo(-100)

        val scopes = map(allowance(-closing), allowance(-14, "1401", "EUR"), allowance(-2, "1403", "GBP"))
            .dataGaps.filter { it.code == "ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER" }.map { it.affectedScope }
        assertThat(scopes).containsExactly("F12.01: GL 1401 EUR", "F12.01: GL 1403 GBP")
    }

    @Test
    fun `F12_02 sorts transfers by direction and leaves other currencies out`() {
        val directions = listOf(
            STAGE_1 to STAGE_2,
            STAGE_2 to STAGE_1,
            STAGE_2 to STAGE_3,
            STAGE_3 to STAGE_2,
            STAGE_1 to STAGE_3,
            STAGE_3 to STAGE_1,
        )
        val transfers = directions.mapIndexed { i, (a, b) -> StageTransferLine("CZK", a, b, (i + 1).toBigDecimal()) } +
            StageTransferLine("EUR", STAGE_1, STAGE_2, BigDecimal(1000))

        val template = F1202Mapper.map(noAllowance, movements(transfers = transfers), asOf)

        assertThat(template.cells.map { it.colRef to it.value.intValueExact() }).containsExactly(
            "c0010" to 1,
            "c0020" to 2,
            "c0030" to 3,
            "c0040" to 4,
            "c0050" to 5,
            "c0060" to 6,
        )
        assertThat(template.cells).allMatch { it.rowRef == "r0070" && it.currency == "CZK" }
        assertThat(template.gapCodes()).containsExactlyInAnyOrder(
            "FOREIGN_CURRENCY_LOANS_NOT_CONVERTED",
            "CREDIT_IMPAIRED_AT_ORIGINATION_NOT_HELD",
            "DEBT_SECURITIES_AND_COMMITMENTS_NOT_ASSESSED",
            "ACCRUED_INTEREST_NOT_CLASSIFIED",
            "STAGE_TRANSFERS_NOT_COMPARABLE_WITH_LEDGER",
            "COUNTERPARTY_SECTOR_NOT_HELD",
        )
    }

    private fun FinrepTemplate.reason(code: String) = dataGaps.single { it.code == code }.reason

    @Test
    fun `each template says what it does with loans that have no assessment`() {
        val weak = movements(*book, unassessed = 2)

        val allowance = F1201Mapper.map(ledger(allowance(-closing)), ledger(allowance(-net)), weak, asOf)
        val transfers = F1202Mapper.map(noAllowance, weak, asOf)

        assertThat(allowance.reason("LOANS_WITHOUT_ASSESSMENT"))
            .startsWith("2 loan(s)").contains("latest earlier allowance is used")
        assertThat(transfers.reason("LOANS_WITHOUT_ASSESSMENT"))
            .startsWith("2 loan(s)").contains("They are not in the figures").doesNotContain("is used")
        assertThat(transfers.cells).hasSize(6)
    }

    @Test
    fun `without a cycle for the date no transfer is stated, not even as zero`() {
        val unknown = F1202Mapper.map(noAllowance, movements(status = null, unassessed = 2), asOf)
        val failed = F1202Mapper.map(noAllowance, movements(status = "FAILED"), asOf)

        assertThat(unknown.cells).isEmpty()
        assertThat(unknown.reason("STAGE_TRANSFERS_NOT_KNOWN")).contains("no amount is stated")
        assertThat(unknown.reason("PROVISIONING_CYCLE_NOT_COMPLETE")).contains("not recorded")
        assertThat(failed.cells).hasSize(6)
        assertThat(failed.gapCodes()).contains("PROVISIONING_CYCLE_NOT_COMPLETE")
            .doesNotContain("STAGE_TRANSFERS_NOT_KNOWN")
    }

    @Test
    fun `within a month only the net movement is compared`() {
        val midMonth = LocalDate.of(2026, 9, 15)
        val laterPostings = ledger(allowance(-closing - 7))

        val tied = F1201Mapper.map(laterPostings, ledger(allowance(-net)), movements(*book), midMonth)
        val untied = F1201Mapper.map(laterPostings, ledger(allowance(-net - 4)), movements(*book), midMonth)
        val monthEnd = F1201Mapper.map(laterPostings, ledger(allowance(-net)), movements(*book), asOf)

        assertThat(tied.gapCodes()).contains("ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH")
            .noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
        assertThat(tied.reason("ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH"))
            .contains("month end only", "2026-09-15", "was not compared")
        assertThat(untied.gapCodes()).contains("ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER")
            .doesNotContain("ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER")
        assertThat(monthEnd.gapCodes()).contains("ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER")
            .doesNotContain("ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH")
    }

    @Test
    fun `errors that offset each other between stages are declared as invisible`() {
        val shifted = arrayOf(line(STAGE_1, 100, 20, 3, -40, -5, 10), line(STAGE_2, 50, 7, 0, 30, -6, -10), book[2])
        val template = F1201Mapper.map(ledger(allowance(-closing)), ledger(allowance(-net)), movements(*shifted), asOf)

        assertThat(template.gapCodes()).noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
        assertThat(template.reason("ALLOWANCE_STAGES_NOT_COMPARABLE_WITH_LEDGER")).contains("not visible")
    }

    @Test
    fun `an unavailable source gives no cells and one reason, never zeros`() {
        val off = AllowanceMovementLookup.unavailable("switched off")
        val balance = ledger(allowance(-closing))

        for (template in listOf(F1201Mapper.map(balance, null, off, asOf), F1202Mapper.map(balance, off, asOf))) {
            assertThat(template.cells).isEmpty()
            assertThat(template.dataGaps.single().code).isEqualTo("ALLOWANCE_MOVEMENTS_UNAVAILABLE")
            assertThat(template.dataGaps.single().reason).isEqualTo("switched off")
        }
    }

    @Test
    fun `every weakness of the source is named`() {
        val weak = movements(*book, status = null, unassessed = 2, ended = 3, demo = 4)
        val template = F1201Mapper.map(ledger(allowance(-closing)), ledger(allowance(-net)), weak, asOf)

        assertThat(template.gapCodes()).contains(
            "PROVISIONING_CYCLE_NOT_COMPLETE",
            "LOANS_WITHOUT_ASSESSMENT",
            "ENDED_LOANS_WITHOUT_RELEASE",
            "DEMONSTRATION_RISK_MODEL",
        )
        assertThat(
            template.dataGaps.single {
                it.code == "MODIFICATION_EFFECT_NOT_SEPARATED"
            }.reason,
        ).contains("1 loan")
        assertThat(
            template.dataGaps.single {
                it.code == "MODEL_CHANGE_EFFECT_NOT_SEPARATED"
            }.reason,
        ).contains("2 loan")
    }

    @Test
    fun `an unbalanced movement answer is not hidden behind a balanced closing balance`() {
        val unbalanced = TrialBalanceSnapshot(listOf(allowance(-net)), ledgerReportsBalanced = false)

        val template = F1201Mapper.map(ledger(allowance(-closing)), unbalanced, movements(*book), asOf)

        assertThat(template.isBalanced).isFalse()
        assertThat(template.balanceVerdict).isEqualTo(BalanceVerdict.AGREED_IMBALANCED)
    }
}
