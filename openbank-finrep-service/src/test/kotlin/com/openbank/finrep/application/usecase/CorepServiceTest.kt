// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.usecase

import com.openbank.finrep.application.port.inbound.GetCorepTemplateQuery
import com.openbank.finrep.application.port.inbound.TrialBalanceEvidence
import com.openbank.finrep.application.port.out.LedgerPort
import com.openbank.finrep.application.port.out.RiskCapitalLookup
import com.openbank.finrep.application.port.out.RiskCapitalResult
import com.openbank.finrep.application.port.out.RiskHqlaLine
import com.openbank.finrep.application.port.out.RiskLiquidityLookup
import com.openbank.finrep.application.port.out.RiskLiquidityPort
import com.openbank.finrep.application.port.out.RiskLiquidityResult
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.infrastructure.observability.FinrepMetricsAdapter
import com.openbank.libs.domain.error.UpstreamFailure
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

class CorepServiceTest {

    private val ledgerPort: LedgerPort = mockk()

    // The REAL metrics adapter over a SimpleMeterRegistry rather than a mock port, so the
    // instrumentation assertions below fail if the use case stops emitting.
    private val registry = SimpleMeterRegistry()

    @Test
    fun `live working preview never reads frozen evidence implicitly`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 7, 31)
        coEvery { ledgerPort.getLiveTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, noLiquidity)

        service.getTemplate(GetCorepTemplateQuery("C_01.00", asOf, TrialBalanceEvidence.LIVE_PREVIEW))

        coVerify(exactly = 1) { ledgerPort.getLiveTrialBalance(asOf) }
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
    }

    @Test
    fun `getTemplate dispatches C_01_00 to the own funds mapper`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        val lines = listOf(
            TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
            TrialBalanceLineDto(code = "2000", accountType = "LIABILITY", net = BigDecimal("300000"), currency = "CZK"),
        )
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(lines, ledgerSays = true)
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, noLiquidity)

        val template = service.getTemplate(GetCorepTemplateQuery(templateId = "C_01.00", asOf = asOf))

        assertThat(template.templateId).isEqualTo("C_01.00")
        assertThat(template.period).isEqualTo(asOf)
        assertThat(template.hasDataGaps).isTrue()
        coVerify(exactly = 1) { ledgerPort.getTrialBalance(asOf) }
    }

    @Test
    fun `getTemplate throws for an unknown or unimplemented COREP template id`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, noLiquidity)

        assertThatThrownBy {
            runBlocking { service.getTemplate(GetCorepTemplateQuery(templateId = "C_05.01", asOf = asOf)) }
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("C_05.01")
    }

    @Test
    fun `a rendered COREP template publishes its flagged data-gap cell count`(): Unit = runBlocking {
        // ADR-0097 forbids silent gaps, so C 01.00's capital-structure rows ship as explicit flagged
        // zeros. That honesty is invisible without a series counting them.
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(
            listOf(
                TrialBalanceLineDto(code = "1000", accountType = "ASSET", net = BigDecimal("500000"), currency = "CZK"),
            ),
            ledgerSays = true,
        )
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, noLiquidity)

        val template = service.getTemplate(GetCorepTemplateQuery(templateId = "C_01.00", asOf = asOf))
        val expectedGaps = template.cells.count { it.isDataGap }

        assertThat(expectedGaps).isGreaterThan(0)
        assertThat(
            registry.get("openbank.finrep.template.data_gap_cells")
                .tag("framework", "corep").tag("template", "C_01.00").summary().totalAmount(),
        ).isEqualTo(expectedGaps.toDouble())
    }

    @Test
    fun `COREP is tagged balanced=not_applicable rather than pretending it balanced`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, noLiquidity)

        service.getTemplate(GetCorepTemplateQuery(templateId = "C_01.00", asOf = asOf))

        assertThat(
            registry.get("openbank.finrep.templates.rendered")
                .tag("service", "finrep").tag("framework", "corep").tag("template", "C_01.00")
                .tag("balanced", "not_applicable")
                .counter().count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `an unimplemented COREP template is counted as a framework-tagged failure`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 6, 30)
        coEvery { ledgerPort.getTrialBalance(asOf) } returns snapshot(emptyList(), ledgerSays = true)
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, noLiquidity)

        assertThatThrownBy {
            runBlocking { service.getTemplate(GetCorepTemplateQuery(templateId = "C_05.01", asOf = asOf)) }
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThat(
            registry.get("openbank.finrep.template.failures")
                .tag("framework", "corep").tag("reason", "unknown_template").counter().count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `figures the mapper refuses are the risk engine's fault and are counted once`(): Unit = runBlocking {
        val contradictory = object : com.openbank.finrep.application.port.out.RiskCapitalPort {
            override suspend fun capitalAt(asOf: LocalDate) = RiskCapitalLookup.found(
                RiskCapitalResult(
                    runId = "run-1",
                    asOf = asOf,
                    parameterSetId = "eu-crr3-sa",
                    parameterSetVersion = "1",
                    currency = "CZK",
                    classes = emptyList(),
                    totalRwa = BigDecimal("500"),
                    currencyCount = 1,
                    unclassifiedBalances = 0,
                ),
            )
        }
        val service = CorepService(ledgerPort, FinrepMetricsAdapter(registry), contradictory, noLiquidity)
        val query = GetCorepTemplateQuery(templateId = "C_02.00", asOf = LocalDate.of(2026, 6, 30))

        assertThatThrownBy { runBlocking { service.getTemplate(query) } }.isInstanceOf(UpstreamFailure::class.java)

        assertThat(
            registry.get("openbank.finrep.template.failures")
                .tag("framework", "corep").tag("reason", "risk_engine_unavailable").counter().count(),
        ).isEqualTo(1.0)
    }

    /**
     * The ledger verdict is passed EXPLICITLY at every call site, never derived from the lines
     * (issue #6011). Deriving it would make both sides of the cross-check move together, and every
     * disagreement case in this file would become structurally unreachable — the vacuity #6010
     * removed one level down, reintroduced in the test instead of the production code.
     */
    private fun snapshot(lines: List<TrialBalanceLineDto>, ledgerSays: Boolean?) =
        TrialBalanceSnapshot(lines = lines, ledgerReportsBalanced = ledgerSays)

    // --- ADR-0313 D6: C 02.00 from the risk engine ---

    @Test
    fun `C_02_00 is read from the risk engine and never from the ledger`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 9, 30)
        val found = object : com.openbank.finrep.application.port.out.RiskCapitalPort {
            override suspend fun capitalAt(asOf: LocalDate) =
                com.openbank.finrep.application.port.out.RiskCapitalLookup.found(
                    com.openbank.finrep.application.port.out.RiskCapitalResult(
                        "run-1", asOf, "eu-crr3-sa", "1", "CZK",
                        listOf(
                            com.openbank.finrep.application.port.out.RiskExposureClass(
                                "bank",
                                BigDecimal("100"),
                                BigDecimal("150"),
                            ),
                        ),
                        BigDecimal("150"), 1, 0,
                    ),
                )
        }
        val template = CorepService(ledgerPort, FinrepMetricsAdapter(registry), found, noLiquidity)
            .getTemplate(GetCorepTemplateQuery(templateId = "C_02.00", asOf = asOf))
        assertThat(template.templateId).isEqualTo("C_02.00")
        assertThat(template.cells.single { it.rowRef == "r0120" }.value).isEqualByComparingTo("150")
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
        coVerify(exactly = 0) { ledgerPort.getLiveTrialBalance(any()) }
    }

    @Test
    fun `an unreachable risk engine is a counted failure, not a report of zeros`(): Unit = runBlocking {
        val down = object : com.openbank.finrep.application.port.out.RiskCapitalPort {
            override suspend fun capitalAt(
                asOf: LocalDate,
            ): com.openbank.finrep.application.port.out.RiskCapitalLookup = error("connection refused")
        }
        assertThatThrownBy {
            runBlocking {
                CorepService(ledgerPort, FinrepMetricsAdapter(registry), down, noLiquidity)
                    .getTemplate(GetCorepTemplateQuery(templateId = "C_02.00", asOf = LocalDate.of(2026, 9, 30)))
            }
        }.hasMessageContaining("connection refused")
        assertThat(
            registry.find("openbank.finrep.template.failures").tag("framework", "corep")
                .tag("reason", "risk_engine_unavailable").counter()?.count(),
        ).isEqualTo(1.0)
    }

    // --- C 72.00 from the risk engine's LCR liquid assets ---

    @Test
    fun `C_72_00 is read from the risk engine's liquidity result and never from the ledger`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 9, 30)
        val found = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate) = RiskLiquidityLookup.found(
                RiskLiquidityResult(
                    "run-1", asOf, "eu-2015-61-crr2", "2", "CZK",
                    listOf(RiskHqlaLine("L1", BigDecimal("1000"), BigDecimal.ZERO, BigDecimal("1000"))),
                    BigDecimal("1000"), BigDecimal.ZERO, BigDecimal.ZERO, 1, 0,
                ),
            )
        }
        val template = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, found)
            .getTemplate(GetCorepTemplateQuery(templateId = "C_72.00", asOf = asOf))
        assertThat(template.templateId).isEqualTo("C_72.00")
        assertThat(template.cells.single { it.rowRef == "r0010" && it.colRef == "c0040" }.value)
            .isEqualByComparingTo("1000")
        assertThat(
            registry.get("openbank.finrep.templates.rendered").tag("template", "C_72.00").counter().count(),
        ).isEqualTo(1.0)
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
        coVerify(exactly = 0) { ledgerPort.getLiveTrialBalance(any()) }
    }

    @Test
    fun `an unreachable risk engine fails C_72_00 as a counted failure, not a report of zeros`(): Unit = runBlocking {
        val down = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate): RiskLiquidityLookup = error("connection refused")
        }
        assertThatThrownBy {
            runBlocking {
                CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, down)
                    .getTemplate(GetCorepTemplateQuery(templateId = "C_72.00", asOf = LocalDate.of(2026, 9, 30)))
            }
        }.hasMessageContaining("connection refused")
        assertThat(
            registry.find("openbank.finrep.template.failures").tag("framework", "corep")
                .tag("reason", "risk_engine_unavailable").counter()?.count(),
        ).isEqualTo(1.0)
    }

    // --- C 73.00 from the same LCR result's outflows ---

    @Test
    fun `C_73_00 is read from the risk engine's liquidity outflows and never from the ledger`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 9, 30)
        val found = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate) = RiskLiquidityLookup.found(
                RiskLiquidityResult(
                    "run-1", asOf, "eu-2015-61-crr2", "2", "CZK", emptyList(),
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 1, 0,
                    outflows = listOf(
                        com.openbank.finrep.application.port.out.RiskOutflowLine(
                            "lcr-retail-less-stable-runoff",
                            BigDecimal("1000"),
                            BigDecimal("0.10"),
                            BigDecimal("100"),
                        ),
                    ),
                    totalOutflows = BigDecimal("100"),
                ),
            )
        }
        val template = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, found)
            .getTemplate(GetCorepTemplateQuery(templateId = "C_73.00", asOf = asOf))
        assertThat(template.templateId).isEqualTo("C_73.00")
        assertThat(template.cells.single { it.rowRef == "r0010" && it.colRef == "c0060" }.value)
            .isEqualByComparingTo("100")
        assertThat(
            registry.get("openbank.finrep.templates.rendered").tag("template", "C_73.00").counter().count(),
        ).isEqualTo(1.0)
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
        coVerify(exactly = 0) { ledgerPort.getLiveTrialBalance(any()) }
    }

    @Test
    fun `an unreachable risk engine fails C_73_00 as a counted failure, not a report of zeros`(): Unit = runBlocking {
        val down = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate): RiskLiquidityLookup = error("connection refused")
        }
        assertThatThrownBy {
            runBlocking {
                CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, down)
                    .getTemplate(GetCorepTemplateQuery(templateId = "C_73.00", asOf = LocalDate.of(2026, 9, 30)))
            }
        }.hasMessageContaining("connection refused")
        assertThat(
            registry.find("openbank.finrep.template.failures").tag("framework", "corep")
                .tag("reason", "risk_engine_unavailable").counter()?.count(),
        ).isEqualTo(1.0)
    }

    // --- C 74.00 from the same LCR result's inflows ---

    @Test
    fun `C_74_00 is read from the risk engine's liquidity inflows and never from the ledger`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 9, 30)
        val found = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate) = RiskLiquidityLookup.found(
                RiskLiquidityResult(
                    "run-1", asOf, "eu-2015-61-crr2", "2", "CZK", emptyList(),
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 1, 0,
                    totalOutflows = BigDecimal("100"),
                    inflows = listOf(
                        com.openbank.finrep.application.port.out.RiskInflowLine(
                            "lcr-retail-loan-inflow",
                            BigDecimal("200"),
                            BigDecimal("0.50"),
                            BigDecimal("100"),
                        ),
                    ),
                    totalInflows = BigDecimal("100"),
                    inflowCap = BigDecimal("75"),
                    cappedInflows = BigDecimal("75"),
                    inflowCapBinding = true,
                ),
            )
        }
        val template = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, found)
            .getTemplate(GetCorepTemplateQuery(templateId = "C_74.00", asOf = asOf))
        assertThat(template.templateId).isEqualTo("C_74.00")
        assertThat(template.cells.single { it.rowRef == "r0010" && it.colRef == "c0140" }.value)
            .isEqualByComparingTo("100")
        assertThat(template.cells.none { it.rowRef == "m0010" }).isTrue()
        assertThat(
            registry.get("openbank.finrep.templates.rendered").tag("template", "C_74.00").counter().count(),
        ).isEqualTo(1.0)
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
        coVerify(exactly = 0) { ledgerPort.getLiveTrialBalance(any()) }
    }

    @Test
    fun `an unreachable risk engine fails C_74_00 as a counted failure, not a report of zeros`(): Unit = runBlocking {
        val down = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate): RiskLiquidityLookup = error("connection refused")
        }
        assertThatThrownBy {
            runBlocking {
                CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, down)
                    .getTemplate(GetCorepTemplateQuery(templateId = "C_74.00", asOf = LocalDate.of(2026, 9, 30)))
            }
        }.hasMessageContaining("connection refused")
        assertThat(
            registry.find("openbank.finrep.template.failures").tag("framework", "corep")
                .tag("reason", "risk_engine_unavailable").counter()?.count(),
        ).isEqualTo(1.0)
    }

    // --- C 76.00 from the same LCR result's calculation ---

    @Test
    fun `C_76_00 is read from the risk engine's LCR calculation and never from the ledger`(): Unit = runBlocking {
        val asOf = LocalDate.of(2026, 9, 30)
        val found = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate) = RiskLiquidityLookup.found(
                RiskLiquidityResult(
                    "run-1", asOf, "eu-2015-61-crr2", "2", "CZK", emptyList(),
                    BigDecimal("150"), BigDecimal.ZERO, BigDecimal.ZERO, 1, 0,
                    totalOutflows = BigDecimal("100"),
                    totalInflows = BigDecimal("100"),
                    inflowCap = BigDecimal("75"),
                    cappedInflows = BigDecimal("75"),
                    inflowCapBinding = true,
                    level2bCapAdjustment = BigDecimal.ZERO,
                    level2CapAdjustment = BigDecimal.ZERO,
                    hqlaStock = BigDecimal("150"),
                    netOutflows = BigDecimal("25"),
                    lcrRatio = BigDecimal("6.000000"),
                ),
            )
        }
        val template = CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, found)
            .getTemplate(GetCorepTemplateQuery(templateId = "C_76.00", asOf = asOf))
        assertThat(template.templateId).isEqualTo("C_76.00")
        assertThat(template.cells.single { it.rowRef == "r0030" }.value).isEqualByComparingTo("600.00")
        assertThat(template.cells.single { it.rowRef == "r0020" }.value).isEqualByComparingTo("25")
        assertThat(
            registry.get("openbank.finrep.templates.rendered").tag("template", "C_76.00").counter().count(),
        ).isEqualTo(1.0)
        coVerify(exactly = 0) { ledgerPort.getTrialBalance(any()) }
        coVerify(exactly = 0) { ledgerPort.getLiveTrialBalance(any()) }
    }

    @Test
    fun `an unreachable risk engine fails C_76_00 as a counted failure, not a report of zeros`(): Unit = runBlocking {
        val down = object : RiskLiquidityPort {
            override suspend fun liquidityAt(asOf: LocalDate): RiskLiquidityLookup = error("connection refused")
        }
        assertThatThrownBy {
            runBlocking {
                CorepService(ledgerPort, FinrepMetricsAdapter(registry), noRiskCapital, down)
                    .getTemplate(GetCorepTemplateQuery(templateId = "C_76.00", asOf = LocalDate.of(2026, 9, 30)))
            }
        }.hasMessageContaining("connection refused")
        assertThat(
            registry.find("openbank.finrep.template.failures").tag("framework", "corep")
                .tag("reason", "risk_engine_unavailable").counter()?.count(),
        ).isEqualTo(1.0)
    }

    private val noLiquidity = object : RiskLiquidityPort {
        override suspend fun liquidityAt(asOf: LocalDate) = RiskLiquidityLookup.unavailable("not wired in this test")
    }

    private val noRiskCapital = object : com.openbank.finrep.application.port.out.RiskCapitalPort {
        override suspend fun capitalAt(asOf: java.time.LocalDate) =
            com.openbank.finrep.application.port.out.RiskCapitalLookup.unavailable("not wired in this test")
    }
}
