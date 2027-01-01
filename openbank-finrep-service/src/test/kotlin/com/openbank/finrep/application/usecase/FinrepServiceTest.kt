// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.usecase

import com.openbank.finrep.application.port.inbound.GetFinrepTemplateQuery
import com.openbank.finrep.application.port.inbound.TrialBalanceEvidence
import com.openbank.finrep.application.port.out.AllowanceMovementLine
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovementPort
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.ExposureQuality
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.ExposureQualityPort
import com.openbank.finrep.application.port.out.LedgerPort
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.model.BalanceVerdict
import com.openbank.finrep.infrastructure.observability.FinrepMetricsAdapter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class FinrepServiceTest {

    private val ledgerPort: LedgerPort = mockk()
    private val exposures: ExposureQualityPort = mockk()
    private val allowances: AllowanceMovementPort = mockk()

    // The REAL metrics adapter over a SimpleMeterRegistry rather than a mock port, so the
    // instrumentation assertions below fail if the use case stops emitting.
    private val registry = SimpleMeterRegistry()

    @Test
    fun `getTemplate dispatches F01_01 to the balance sheet mapper`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        val lines = listOf(
            TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
            TrialBalanceLineDto(
                code = "2000",
                accountType = "LIABILITY",
                net = BigDecimal("-300000"),
                currency = "CZK",
            ),
            TrialBalanceLineDto(code = "4100", accountType = "INCOME", net = BigDecimal("-260000"), currency = "CZK"),
            TrialBalanceLineDto(code = "5100", accountType = "EXPENSE", net = BigDecimal("60000"), currency = "CZK"),
        )
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(lines, ledgerSays = true)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf))

        assertThat(template.templateId).isEqualTo("F01.01")
        assertThat(template.period).isEqualTo(asOf)
        assertThat(template.cells.single { it.rowRef == "r0380" }.value).isEqualByComparingTo("500000")
        coVerify(exactly = 1) { ledgerPort.getTrialBalance(asOf) }
    }

    @Test
    fun `getTemplate dispatches F02_00 to the P&L mapper`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        val lines = listOf(
            TrialBalanceLineDto(code = "4100", accountType = "INCOME", net = BigDecimal("-120000"), currency = "CZK"),
            TrialBalanceLineDto(code = "5100", accountType = "EXPENSE", net = BigDecimal("80000"), currency = "CZK"),
        )
        coEvery { ledgerPort.getYearToDateMovements(asOf) } returns snapshot(lines, ledgerSays = true)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery(templateId = "F02.00", asOf = asOf))

        assertThat(template.templateId).isEqualTo("F02.00")
        assertThat(template.cells).anyMatch { it.rowRef == "r0670" && it.value == BigDecimal("40000") }
        coVerify(exactly = 1) { ledgerPort.getYearToDateMovements(asOf) }
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
    }

    @Test
    fun `F02 live preview reads period movements rather than cumulative stock`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        val movements = listOf(
            TrialBalanceLineDto("4100", "INCOME", BigDecimal("-120000"), "CZK"),
            TrialBalanceLineDto("5100", "EXPENSE", BigDecimal("80000"), "CZK"),
        )
        coEvery { ledgerPort.getLiveYearToDateMovements(asOf) } returns snapshot(movements, ledgerSays = true)

        val template = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry)).getTemplate(
            GetFinrepTemplateQuery("F02.00", asOf, TrialBalanceEvidence.LIVE_PREVIEW),
        )

        assertThat(template.cells).anyMatch { it.rowRef == "r0670" && it.value == BigDecimal("40000") }
        coVerify(exactly = 1) { ledgerPort.getLiveYearToDateMovements(asOf) }
        coVerify(exactly = 0) { ledgerPort.getLiveTrialBalance(any()) }
    }

    @Test
    fun `getTemplate dispatches F01_02 and F01_03 with official coordinates and signs`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        val lines = listOf(
            TrialBalanceLineDto("1000", "ASSET", BigDecimal("500000"), "CZK"),
            TrialBalanceLineDto("2000", "LIABILITY", BigDecimal("-300000"), "CZK"),
            TrialBalanceLineDto("4100", "INCOME", BigDecimal("-260000"), "CZK"),
            TrialBalanceLineDto("5100", "EXPENSE", BigDecimal("60000"), "CZK"),
        )
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(lines, ledgerSays = true)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val liabilities = service.getTemplate(GetFinrepTemplateQuery("F01.02", asOf))
        val equity = service.getTemplate(GetFinrepTemplateQuery("F01.03", asOf))

        assertThat(liabilities.cells.single { it.rowRef == "r0300" }.value).isEqualByComparingTo("300000")
        assertThat(equity.cells.single { it.rowRef == "r0300" }.value).isEqualByComparingTo("200000")
        assertThat(equity.cells.single { it.rowRef == "r0310" }.value).isEqualByComparingTo("500000")
        assertThat(registry.get("openbank.finrep.templates.rendered").tag("template", "F01.02").counter().count())
            .isEqualTo(1.0)
        assertThat(registry.get("openbank.finrep.templates.rendered").tag("template", "F01.03").counter().count())
            .isEqualTo(1.0)
    }

    @Test
    fun `getTemplate throws for an unknown template id`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        assertThatThrownBy {
            runBlocking { service.getTemplate(GetFinrepTemplateQuery(templateId = "F99.99", asOf = asOf)) }
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("F99.99")
    }

    @Test
    fun `a rendered template publishes its input size, cell count and balanced flag`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(
            listOf(
                TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
                TrialBalanceLineDto(
                    code = "2000",
                    accountType = "LIABILITY",
                    net = BigDecimal("-300000"),
                    currency = "CZK",
                ),
                TrialBalanceLineDto(
                    code = "4000",
                    accountType = "INCOME",
                    net = BigDecimal("-260000"),
                    currency = "CZK",
                ),
                TrialBalanceLineDto(
                    code = "5000",
                    accountType = "EXPENSE",
                    net = BigDecimal("60000"),
                    currency = "CZK",
                ),
            ),
            ledgerSays = true,
        )
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf))

        assertThat(
            registry.get("openbank.finrep.templates.rendered")
                .tag("service", "finrep").tag("framework", "finrep").tag("template", "F01.01")
                .tag("balanced", "true")
                .tag("balance_verdict", "agreed_balanced")
                .counter().count(),
        ).isEqualTo(1.0)
        assertThat(
            registry.get("openbank.finrep.template.render.duration").tag("template", "F01.01").timer().count(),
        ).isEqualTo(1L)
        assertThat(
            registry.get("openbank.finrep.trial_balance.lines").tag("template", "F01.01").summary().totalAmount(),
        ).isEqualTo(4.0)
        assertThat(
            registry.get("openbank.finrep.template.cells").tag("template", "F01.01").summary().totalAmount(),
        ).isEqualTo(template.cells.size.toDouble())
    }

    @Test
    fun `the balanced tag takes the value FALSE for a trial balance that does not tie out`(): Unit = runBlocking {
        // The falsification half of the test above, and the reason issue #5987 was filed: while both
        // mappers passed a hardcoded `true`, this series had exactly ONE reachable value, so an alert
        // built on it could never fire and the tag looked like health monitoring while measuring
        // nothing. Asserting `balanced=false` is reachable is what makes the tag worth alerting on.
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(
            listOf(
                TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
                TrialBalanceLineDto(
                    code = "2000",
                    accountType = "LIABILITY",
                    net = BigDecimal("-410000"),
                    currency = "CZK",
                ),
            ),
            ledgerSays = false,
        )
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf))

        assertThat(template.isBalanced).isFalse()
        assertThat(template.balanceVerdict).isEqualTo(BalanceVerdict.AGREED_IMBALANCED)
        assertThat(
            registry.get("openbank.finrep.templates.rendered")
                .tag("framework", "finrep").tag("template", "F01.01").tag("balanced", "false")
                .tag("balance_verdict", "agreed_imbalanced")
                .counter().count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `a TRUNCATED response that still ties out is blocked and reported as a disagreement`(): Unit = runBlocking {
        // Issue #6011, and the case neither source can catch alone. Ledger sealed a trial balance
        // that does NOT tie out and said so (`balanced = false`); the lines that reached finrep are
        // a subset that happens to sum to zero per currency — a capped or paginated `lines` array,
        // a filtering proxy, a partial deserialisation. finrep's own recomputation (#6010) is
        // SATISFIED here, so on its own it renders a well-formed 200 of under-reported figures, and
        // `trial_balance.lines` shows no collapse either, because lines did arrive.
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(
            listOf(
                TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
                TrialBalanceLineDto(
                    code = "2000",
                    accountType = "LIABILITY",
                    net = BigDecimal("-500000"),
                    currency = "CZK",
                ),
            ),
            ledgerSays = false,
        )
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf))

        assertThat(template.balanceVerdict).isEqualTo(BalanceVerdict.SOURCES_DISAGREE)
        assertThat(template.isBalanced).isFalse()
        // The disagreement gets its OWN series value: an operator has to be able to tell "the books
        // do not balance" (ledger's problem) from "the evidence I was given is not the evidence
        // ledger sealed" (transport's problem). One boolean cannot say which.
        assertThat(
            registry.get("openbank.finrep.templates.rendered")
                .tag("framework", "finrep").tag("template", "F01.01").tag("balanced", "false")
                .tag("balance_verdict", "sources_disagree")
                .counter().count(),
        ).isEqualTo(1.0)
        assertThat(
            registry.get("openbank.finrep.trial_balance.lines").tag("template", "F01.01").summary().totalAmount(),
        ).describedAs("the line-count detector sees nothing wrong — lines DID arrive").isEqualTo(2.0)
    }

    @Test
    fun `a ledger response carrying NO verdict is blocked, and not as an imbalance`(): Unit = runBlocking {
        // Absence is a third state. Ledger declares `balanced` unconditionally and the committed
        // pact pins it, so a response without one is a contract change — which must block a
        // regulatory submission, but must never be reported as the bank's books failing to balance.
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(
            listOf(
                TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
                TrialBalanceLineDto(
                    code = "2000",
                    accountType = "LIABILITY",
                    net = BigDecimal("-500000"),
                    currency = "CZK",
                ),
            ),
            ledgerSays = null,
        )
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf))

        assertThat(template.balanceVerdict).isEqualTo(BalanceVerdict.LEDGER_FLAG_ABSENT)
        assertThat(template.isBalanced).isFalse()
        assertThat(
            registry.get("openbank.finrep.templates.rendered")
                .tag("template", "F01.01").tag("balance_verdict", "ledger_flag_absent")
                .counter().count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `an empty trial balance is still sampled, because a report of zeros still returns 200`(): Unit = runBlocking {
        // This is the under-reporting detector: a truncated ledger response renders a well-formed
        // template of honest-looking zeros, and `trial_balance.lines` is the only series that shows it.
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf))

        val lines = registry.get("openbank.finrep.trial_balance.lines").tag("template", "F01.01").summary()
        assertThat(lines.count()).isEqualTo(1L)
        assertThat(lines.totalAmount()).isEqualTo(0.0)
    }

    @Test
    fun `an unknown template is counted WITHOUT its caller-supplied id as a tag`(): Unit = runBlocking {
        // Cardinality contract: the template id is a path parameter, so tagging the failure with it
        // would let any client mint unbounded series.
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        assertThatThrownBy {
            runBlocking { service.getTemplate(GetFinrepTemplateQuery(templateId = "F99.99", asOf = asOf)) }
        }.isInstanceOf(IllegalArgumentException::class.java)

        val failures = registry.get("openbank.finrep.template.failures")
            .tag("framework", "finrep").tag("reason", "unknown_template").counter()
        assertThat(failures.count()).isEqualTo(1.0)
        assertThat(failures.id.tags.map { it.key }).doesNotContain("template")
    }

    @Test
    fun `a ledger outage is counted as ledger_unavailable and still rethrown`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } throws RuntimeException("ledger-service unreachable")
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        assertThatThrownBy {
            runBlocking { service.getTemplate(GetFinrepTemplateQuery(templateId = "F01.01", asOf = asOf)) }
        }.isInstanceOf(RuntimeException::class.java)

        assertThat(
            registry.get("openbank.finrep.template.failures")
                .tag("framework", "finrep").tag("reason", "ledger_unavailable").counter().count(),
        ).isEqualTo(1.0)
        // No render happened, so nothing must claim one did.
        assertThat(registry.find("openbank.finrep.templates.rendered").counters()).isEmpty()
    }

    /**
     * The ledger verdict is passed EXPLICITLY at every call site, never derived from the lines
     * (issue #6011). Deriving it would make both sides of the cross-check move together, and every
     * disagreement case in this file would become structurally unreachable — the vacuity #6010
     * removed one level down, reintroduced in the test instead of the production code.
     */
    @Test
    fun `F18 and F19 read the ledger stock and the credit quality of the same date`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        coEvery { exposures.exposureQualityAt(asOf) } returns
            ExposureQualityLookup.found(ExposureQuality(asOf, "COMPLETE", 0, 0, 0, emptyList()))
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        for (id in listOf("F18.00", "F19.00")) {
            val template = service.getTemplate(GetFinrepTemplateQuery(id, asOf))
            assertThat(template.templateId).isEqualTo(id)
            assertThat(template.cells).isNotEmpty()
        }
        coVerify(exactly = 2) { exposures.exposureQualityAt(asOf) }
    }

    @Test
    fun `a failed lending read fails the render and is counted under its own reason`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        coEvery { exposures.exposureQualityAt(asOf) } throws IllegalStateException("lending down")
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        assertThatThrownBy { runBlocking { service.getTemplate(GetFinrepTemplateQuery("F18.00", asOf)) } }
            .hasMessageContaining("lending down")

        val counted = registry.meters.filter { m -> m.id.tags.any { it.value.equals("LENDING_UNAVAILABLE", true) } }
        assertThat(counted).hasSize(1)
    }

    /** Opening 100, closing 130: the ledger must show -130 at the date and -30 for the year. */
    private fun recorded(asOf: LocalDate): AllowanceMovementLookup {
        val zero = BigDecimal.ZERO
        val line = AllowanceMovementLine(
            currency = "CZK",
            stage = LoanStage.STAGE_1,
            opening = BigDecimal(100),
            origination = zero,
            firstAssessment = zero,
            creditRiskChange = BigDecimal(30),
            derecognition = zero,
            writeOff = zero,
            closing = BigDecimal(130),
        )
        return AllowanceMovementLookup.found(
            AllowanceMovements(asOf.withDayOfYear(1), asOf, "COMPLETE", 0, 0, 0, 0, 0, listOf(line), emptyList()),
        )
    }

    private fun allowance(net: Int) = snapshot(
        listOf(
            TrialBalanceLineDto("1400", "ASSET", BigDecimal(net), "CZK"),
            TrialBalanceLineDto("5000", "EXPENSE", BigDecimal(-net), "CZK"),
        ),
        ledgerSays = true,
    )

    @Test
    fun `F12 compares the year so far with the ledger's balance and movements of the same evidence`(): Unit =
        runBlocking {
            val asOf = LocalDate.of(2026, 6, 30)
            coEvery { ledgerPort.getTrialBalance(asOf) } returns allowance(-130)
            coEvery { ledgerPort.getYearToDateMovements(asOf) } returns allowance(-30)
            coEvery { ledgerPort.getLiveTrialBalance(asOf) } returns allowance(-131)
            coEvery { ledgerPort.getLiveYearToDateMovements(asOf) } returns allowance(-32)
            coEvery { allowances.allowanceMovements(LocalDate.of(2026, 1, 1), asOf) } returns recorded(asOf)
            val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

            val frozen = service.getTemplate(GetFinrepTemplateQuery("F12.01", asOf))
            val live = service.getTemplate(GetFinrepTemplateQuery("F12.01", asOf, TrialBalanceEvidence.LIVE_PREVIEW))
            val transfers = service.getTemplate(GetFinrepTemplateQuery("F12.02", asOf))

            assertThat(frozen.dataGaps.map { it.code }).noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
            val differences = live.dataGaps.filter { it.code.endsWith("NOT_TIED_TO_LEDGER") }.map { it.reason }
            assertThat(differences).hasSize(2)
            assertThat(differences.first()).contains("-131 CZK")
            assertThat(differences.last()).contains("-32 CZK")
            assertThat(frozen.cells.single { it.rowRef == "r0080" && it.colRef == "c0100" }.value)
                .isEqualByComparingTo("-130")
            assertThat(transfers.templateId).isEqualTo("F12.02")
            assertThat(transfers.cells).hasSize(6)
        }

    @Test
    fun `F12_01 within a month does not compare the month-end balance with lending`(): Unit = runBlocking {
        val midMonth = LocalDate.of(2026, 6, 15)
        coEvery { ledgerPort.getLiveTrialBalance(midMonth) } returns allowance(-170)
        coEvery { ledgerPort.getLiveYearToDateMovements(midMonth) } returns allowance(-30)
        coEvery { allowances.allowanceMovements(any(), midMonth) } returns recorded(midMonth)
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val preview = service.getTemplate(
            GetFinrepTemplateQuery("F12.01", midMonth, TrialBalanceEvidence.LIVE_PREVIEW),
        )

        assertThat(preview.dataGaps.map { it.code }).contains("ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH")
            .noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
    }

    @Test
    fun `with the movement read off F12_01 renders without asking for the year to date`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns allowance(-130)
        coEvery { ledgerPort.getYearToDateMovements(asOf) } throws IllegalStateException("May is not attested")
        coEvery { allowances.allowanceMovements(any(), asOf) } returns AllowanceMovementLookup.unavailable("off")
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        val template = service.getTemplate(GetFinrepTemplateQuery("F12.01", asOf))

        assertThat(template.cells).isEmpty()
        assertThat(template.dataGaps.map { it.code }).containsExactly("ALLOWANCE_MOVEMENTS_UNAVAILABLE")
        coVerify(exactly = 0) { ledgerPort.getYearToDateMovements(any()) }
    }

    @Test
    fun `a failed movement read fails F12 and is counted under the service that failed`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns allowance(-130)
        coEvery { ledgerPort.getYearToDateMovements(asOf) } throws IllegalStateException("ledger down")
        coEvery { allowances.allowanceMovements(any(), asOf) } returns recorded(asOf) andThenThrows
            IllegalStateException("lending down")
        val service = FinrepService(ledgerPort, exposures, allowances, FinrepMetricsAdapter(registry))

        for ((id, message, reason) in listOf(
            Triple("F12.01", "ledger down", "LEDGER_UNAVAILABLE"),
            Triple("F12.02", "lending down", "LENDING_UNAVAILABLE"),
        )) {
            assertThatThrownBy { runBlocking { service.getTemplate(GetFinrepTemplateQuery(id, asOf)) } }
                .hasMessageContaining(message)
            assertThat(registry.meters.filter { m -> m.id.tags.any { it.value.equals(reason, true) } })
                .describedAs(reason).hasSize(1)
        }
    }

    private fun snapshot(lines: List<TrialBalanceLineDto>, ledgerSays: Boolean?) =
        TrialBalanceSnapshot(lines = lines, ledgerReportsBalanced = ledgerSays)
}
