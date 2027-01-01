// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import com.openbank.finrep.application.port.out.ExposureQuality
import com.openbank.finrep.application.port.out.ExposureQualityLine
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.model.FinrepTemplate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class LoanQualityMappersTest {
    private val asOf = LocalDate.of(2026, 11, 30)

    @Suppress("LongParameterList")
    private fun loan(
        gross: Int,
        stage: String,
        dpd: Int,
        ecl: Int = 0,
        forborne: Boolean = false,
        before: Boolean? = null,
        since: Boolean = false,
        collateral: Int = 0,
        guarantees: Int = 0,
        currency: String = "CZK",
        demo: Boolean = false,
    ) = ExposureQualityLine(
        currency, stage, dpd, forborne, before, since, demo,
        gross.toBigDecimal(), ecl.toBigDecimal(), collateral.toBigDecimal(), guarantees.toBigDecimal(),
    )

    private fun gl(code: String, net: Int, type: String = "ASSET") =
        TrialBalanceLineDto(code, type, net.toBigDecimal(), "CZK")

    private fun ledger(principal: Int, allowance: Int, vararg more: TrialBalanceLineDto): TrialBalanceSnapshot {
        val assets = listOf(gl("1200", principal), gl("1400", -allowance)) + more
        val total = assets.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.net) }
        return TrialBalanceSnapshot(assets + gl("3000", -total.toInt(), "EQUITY"), ledgerReportsBalanced = true)
    }

    private fun quality(
        vararg lines: ExposureQualityLine,
        status: String? = "COMPLETE",
        unassessed: Long = 0,
        foreignSecurity: Long = 0,
        unrecorded: Long = 0,
    ) = ExposureQualityLookup.found(
        ExposureQuality(asOf, status, unassessed, foreignSecurity, unrecorded, lines.toList()),
    )

    private fun FinrepTemplate.at(column: String): Int =
        cells.single { it.rowRef == "r0070" && it.colRef == column }.value.intValueExact()

    private fun FinrepTemplate.gapCodes() = dataGaps.map { it.code }

    @Test
    fun `F18 sorts recorded days past due into the bands, boundaries included`() {
        val template = F1800Mapper.map(
            ledger(principal = 4095, allowance = 78),
            quality(
                loan(1, "STAGE_1", 30, ecl = 1),
                loan(2, "STAGE_2", 31, ecl = 2),
                loan(4, "STAGE_2", 90, ecl = 3),
                loan(8, "STAGE_3", 90, ecl = 4),
                loan(16, "STAGE_3", 91, ecl = 5),
                loan(32, "STAGE_3", 180, ecl = 6),
                loan(64, "STAGE_3", 181, ecl = 7),
                loan(128, "STAGE_3", 365, ecl = 8),
                loan(256, "STAGE_3", 366, ecl = 9),
                loan(512, "STAGE_3", 731, ecl = 10),
                loan(1024, "STAGE_3", 1827, ecl = 11),
                loan(2048, "STAGE_3", 2558, ecl = 12),
            ),
            asOf,
        )

        val gross = mapOf(
            "c0010" to 4095, "c0020" to 7, "c0030" to 1, "c0055" to 6, "c0056" to 1, "c0057" to 6, "c0060" to 4088,
            "c0070" to 8, "c0080" to 48, "c0090" to 192, "c0101" to 256, "c0102" to 512, "c0106" to 1024,
            "c0107" to 2048, "c0110" to 4088, "c0121" to 4088,
        )
        val impairment = mapOf(
            "c0130" to -78, "c0140" to -6, "c0910" to -5, "c0141" to -1, "c0142" to -5, "c0150" to -72,
            "c0160" to -4, "c0170" to -11, "c0180" to -15, "c0191" to -9, "c0192" to -10, "c0196" to -11,
            "c0197" to -12, "c0951" to -72,
        )
        for ((column, expected) in gross + impairment) {
            assertThat(template.at(column)).describedAs(column).isEqualTo(expected)
        }
        assertThat(template.isBalanced).isTrue()
        assertThat(template.gapCodes())
            .containsExactlyInAnyOrder("COUNTERPARTY_SECTOR_NOT_HELD", "CREDIT_IMPAIRED_AT_ORIGINATION_NOT_HELD")
    }

    @Test
    fun `a leap day does not push an exact anniversary into the next band`() {
        // 2023-11-30 to 2024-11-30 is 366 days, because of 29 February 2024.
        val date = LocalDate.of(2024, 11, 30)
        val lookup = ExposureQualityLookup.found(
            ExposureQuality(date, "COMPLETE", 0, 0, 0, listOf(loan(1, "STAGE_3", 366), loan(2, "STAGE_3", 367))),
        )

        val template = F1800Mapper.map(ledger(3, 0), lookup, date)

        assertThat(listOf("c0090", "c0101").map { template.at(it) }).containsExactly(1, 2)
    }

    @Test
    fun `F19 probation column also holds a loan that defaulted after the measure and was cured`() {
        val template = F1900Mapper.map(
            ledger(111, 0),
            quality(
                loan(1, "STAGE_1", 0, forborne = true, before = false, since = true),
                loan(10, "STAGE_1", 0, forborne = true, before = false),
                loan(100, "STAGE_3", 95, forborne = true, before = false, since = true),
            ),
            asOf,
        )

        assertThat(listOf("c0050", "c0110").map { template.at(it) }).containsExactly(1, 0)
    }

    @Test
    fun `F18 splits collateral and guarantees by performing status`() {
        val template = F1800Mapper.map(
            ledger(300, 0),
            quality(
                loan(100, "STAGE_1", 0, collateral = 40, guarantees = 5),
                loan(200, "STAGE_3", 120, collateral = 70, guarantees = 9),
            ),
            asOf,
        )

        assertThat(listOf("c0201", "c0200", "c0205", "c0210").map { template.at(it) }).containsExactly(40, 70, 5, 9)
    }

    @Test
    fun `F19 counts only forborne loans and keeps the status before forbearance apart`() {
        val template = F1900Mapper.map(
            ledger(1111, 15),
            quality(
                loan(1000, "STAGE_1", 0, ecl = 1),
                loan(100, "STAGE_1", 0, ecl = 2, forborne = true, before = true, collateral = 30, guarantees = 3),
                loan(1, "STAGE_1", 0, ecl = 0, forborne = true, before = null),
                loan(10, "STAGE_3", 120, ecl = 12, forborne = true, before = false, collateral = 4, guarantees = 2),
            ),
            asOf,
        )

        val expected = mapOf(
            "c0010" to 111, "c0020" to 101, "c0030" to 101, "c0050" to 100, "c0060" to 10, "c0070" to 10,
            "c0090" to 10, "c0100" to 10, "c0110" to 0, "c0120" to -14, "c0130" to -2, "c0140" to -12,
            "c0150" to -12, "c0170" to 34, "c0175" to 4, "c0180" to 5, "c0185" to 2,
        )
        for ((column, value) in expected) assertThat(template.at(column)).describedAs(column).isEqualTo(value)
        assertThat(template.gapCodes()).containsExactlyInAnyOrder(
            "COUNTERPARTY_SECTOR_NOT_HELD",
            "REFINANCING_NOT_RECORDED",
            "FORBEARANCE_EXIT_RULE_NOT_HELD",
            "STATUS_BEFORE_FORBEARANCE_UNKNOWN",
        )
    }

    @Test
    fun `a book with no forborne loan is zero, without the forbearance-rule gaps`() {
        val template = F1900Mapper.map(ledger(50, 0), quality(loan(50, "STAGE_1", 0)), asOf)

        assertThat(template.cells).isNotEmpty().allMatch { it.value.signum() == 0 }
        assertThat(template.gapCodes())
            .containsExactlyInAnyOrder("COUNTERPARTY_SECTOR_NOT_HELD", "REFINANCING_NOT_RECORDED")
    }

    @Test
    fun `within a month the month-end ledger balance is not compared with the loans at the date`() {
        val midMonth = LocalDate.of(2026, 11, 16)
        val laterPostings = ledger(principal = 130, allowance = 9, gl("1300", 3))
        val loans = quality(loan(100, "STAGE_1", 0, ecl = 5))

        for (map in listOf(F1800Mapper::map, F1900Mapper::map)) {
            val within = map(laterPostings, loans, midMonth)
            val monthEnd = map(laterPostings, loans, asOf)

            assertThat(within.gapCodes())
                .contains("LOAN_BALANCES_NOT_COMPARED_WITHIN_MONTH", "ACCRUED_INTEREST_NOT_CLASSIFIED")
                .noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
            assertThat(within.dataGaps.single { it.code == "LOAN_BALANCES_NOT_COMPARED_WITHIN_MONTH" }.reason)
                .contains("month end only", "2026-11-16", "not compared")
            assertThat(within.dataGaps.single { it.code == "ACCRUED_INTEREST_NOT_CLASSIFIED" }.reason)
                .contains("3 CZK, the ledger balance at 2026-11-30")
            assertThat(within.cells).isEqualTo(monthEnd.cells)
            assertThat(monthEnd.gapCodes())
                .contains("LOAN_BOOK_NOT_TIED_TO_LEDGER", "LOAN_ALLOWANCE_NOT_TIED_TO_LEDGER")
                .doesNotContain("LOAN_BALANCES_NOT_COMPARED_WITHIN_MONTH")
        }
    }

    @Test
    fun `an unavailable source gives no cells and one reason, never zeros`() {
        for (map in listOf(F1800Mapper::map, F1900Mapper::map)) {
            val template = map(ledger(50, 0), ExposureQualityLookup.unavailable("switched off"), asOf)

            assertThat(template.cells).isEmpty()
            assertThat(template.dataGaps.single().code).isEqualTo("EXPOSURE_QUALITY_UNAVAILABLE")
            assertThat(template.dataGaps.single().reason).isEqualTo("switched off")
        }
    }

    @Test
    fun `every weakness of the source is named`() {
        val template = F1800Mapper.map(
            ledger(120, 7, gl("1300", 3), gl("1500", 900)),
            quality(
                loan(100, "STAGE_1", 95, ecl = 5, demo = true),
                loan(77, "STAGE_1", 0, currency = "EUR"),
                status = null,
                unassessed = 2,
                foreignSecurity = 1,
                unrecorded = 1,
            ),
            asOf,
        )

        assertThat(template.gapCodes()).contains(
            "PROVISIONING_CYCLE_NOT_COMPLETE",
            "LOANS_WITHOUT_ASSESSMENT",
            "DEMONSTRATION_RISK_MODEL",
            "FOREIGN_CURRENCY_LOANS_NOT_CONVERTED",
            "FOREIGN_CURRENCY_SECURITY_NOT_CONVERTED",
            "FORBEARANCE_MEASURE_NOT_RECORDED",
            "LOAN_BOOK_NOT_TIED_TO_LEDGER",
            "LOAN_ALLOWANCE_NOT_TIED_TO_LEDGER",
            "ACCRUED_INTEREST_NOT_CLASSIFIED",
            "TREASURY_EXPOSURES_NOT_ASSESSED",
            "PERFORMING_OVER_90_DAYS",
        )
        assertThat(template.at("c0010")).describedAs("EUR is never added to CZK").isEqualTo(100)
        assertThat(template.dataGaps.single { it.code == "LOAN_BOOK_NOT_TIED_TO_LEDGER" }.reason)
            .contains("100 CZK", "120 CZK")
    }
}
