// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.finrep.infrastructure.client

import com.openbank.libs.domain.error.UpstreamFailure
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class LedgerAdapterTest {

    @Test
    fun `frozen F02 requires every current-year month and valid anchors`(): Unit = runBlocking {
        val client = mockk<LedgerRestClient>()
        val asOf = LocalDate.parse("2026-02-28")
        val valid = ClosedPeriodTrialBalanceResponse(
            period = "MONTH:2026-02",
            from = LocalDate.parse("2026-01-01"),
            to = asOf,
            balanced = true,
            lines = listOf(TrialBalanceLineResponse("4100", "INCOME", BigDecimal("-1300"), "CZK")),
            sourcePeriods = listOf("MONTH:2026-01", "MONTH:2026-02"),
            sourceContentHashes = listOf("a".repeat(64), "b".repeat(64)),
        )
        every { client.getYearToDateMovements(asOf.toString()) } returns Uni.createFrom().item(valid)
        assertThat(LedgerAdapter(client).getYearToDateMovements(asOf).lines.single().net)
            .isEqualByComparingTo("-1300")
        every { client.getYearToDateMovements(asOf.toString()) } returns Uni.createFrom().item(
            valid.copy(sourcePeriods = listOf("MONTH:2026-02")),
        )
        assertThatThrownBy { runBlocking { LedgerAdapter(client).getYearToDateMovements(asOf) } }
            .isInstanceOf(UpstreamFailure::class.java)
        Unit
    }

    @Test
    fun `frozen F02 rejects a midmonth date before calling ledger`(): Unit = runBlocking {
        val client = mockk<LedgerRestClient>()
        assertThatThrownBy {
            runBlocking { LedgerAdapter(client).getYearToDateMovements(LocalDate.parse("2026-02-15")) }
        }.isInstanceOf(IllegalArgumentException::class.java)
        verify(exactly = 0) { client.getYearToDateMovements(any()) }
        Unit
    }

    @Test
    fun `live F02 preview is bounded to the exact date`(): Unit = runBlocking {
        val client = mockk<LedgerRestClient>()
        val asOf = LocalDate.parse("2026-02-15")
        every { client.getLiveYearToDateMovements(asOf.toString()) } returns Uni.createFrom().item(
            ClosedPeriodTrialBalanceResponse(
                period = "MONTH:2026-02",
                from = LocalDate.parse("2026-01-01"),
                to = asOf,
                balanced = true,
                lines = emptyList(),
            ),
        )
        assertThat(LedgerAdapter(client).getLiveYearToDateMovements(asOf).lines).isEmpty()
        verify(exactly = 1) { client.getLiveYearToDateMovements(asOf.toString()) }
        Unit
    }

    @Test
    fun `F02 movement reads use distinct frozen and live period endpoints`(): Unit = runBlocking {
        val client = mockk<LedgerRestClient>()
        val asOf = LocalDate.parse("2026-06-30")
        val movements = ClosedPeriodTrialBalanceResponse(
            period = "MONTH:2026-06",
            balanced = true,
            lines = listOf(TrialBalanceLineResponse("4100", "INCOME", BigDecimal("-120"), "CZK")),
        )
        every { client.getFrozenPeriodMovements(asOf.toString()) } returns Uni.createFrom().item(movements)
        every { client.getLivePeriodMovements(asOf.toString()) } returns Uni.createFrom().item(movements)

        val adapter = LedgerAdapter(client)
        assertThat(adapter.getFrozenPeriodMovements(asOf).lines.single().net).isEqualByComparingTo("-120")
        assertThat(adapter.getLivePeriodMovements(asOf).lines.single().net).isEqualByComparingTo("-120")
        verify(exactly = 1) { client.getFrozenPeriodMovements("2026-06-30") }
        verify(exactly = 1) { client.getLivePeriodMovements("2026-06-30") }
        verify(exactly = 0) { client.getTrialBalance(any()) }
        verify(exactly = 0) { client.getLiveTrialBalance(any()) }
    }

    @Test
    fun `live preview uses the explicit mutable period endpoint and preserves the balance verdict`(): Unit =
        runBlocking {
            val client = mockk<LedgerRestClient>()
            val asOf = LocalDate.parse("2026-07-31")
            every { client.getLiveTrialBalance(asOf.toString()) } returns Uni.createFrom().item(
                ClosedPeriodTrialBalanceResponse(
                    period = "2026-07",
                    balanced = true,
                    lines = listOf(TrialBalanceLineResponse("1000", "ASSET", BigDecimal("1250.50"), "CZK")),
                ),
            )

            val snapshot = LedgerAdapter(client).getLiveTrialBalance(asOf)

            assertThat(snapshot.ledgerReportsBalanced).isTrue()
            assertThat(snapshot.lines.single().net).isEqualByComparingTo("1250.50")
            verify(exactly = 1) { client.getLiveTrialBalance("2026-07-31") }
            verify(exactly = 0) { client.getTrialBalance(any()) }
        }

    @Test
    fun `closed periods use the complete date range and preserve ledger evidence`(): Unit = runBlocking {
        val client = mockk<LedgerRestClient>()
        every { client.listClosedPeriods("1970-01-01", "9999-12-31") } returns Uni.createFrom().item(
            listOf(
                ClosedPeriodResponse(
                    periodType = "MONTH",
                    to = LocalDate.parse("2026-06-30"),
                    status = "FROZEN",
                    evidenceState = "LINES_V1",
                ),
            ),
        )

        val periods = LedgerAdapter(client).listClosedPeriods()

        assertThat(periods).hasSize(1)
        val period = periods.single()
        assertThat(period.periodType).isEqualTo("MONTH")
        assertThat(period.to).isEqualTo(LocalDate.parse("2026-06-30"))
        assertThat(period.status).isEqualTo("FROZEN")
        assertThat(period.evidenceState).isEqualTo("LINES_V1")
        verify(exactly = 1) { client.listClosedPeriods("1970-01-01", "9999-12-31") }
    }
}
