// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.application.usecase

import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.tax.application.port.out.ReturnAssemblyData
import com.openbank.tax.application.port.out.ReturnCatalogueSource
import com.openbank.tax.application.port.out.ReturnDataPort
import com.openbank.tax.application.port.out.ReturnDataUnavailableException
import com.openbank.tax.application.port.out.StatutoryReturnHistoryRepository
import com.openbank.tax.application.port.out.StatutoryReturnMetricsPort
import com.openbank.tax.application.port.out.StatutoryReturnRepository
import com.openbank.tax.domain.model.TaxConflictException
import com.openbank.tax.domain.model.TaxValidationException
import com.openbank.tax.domain.returns.DeadlineBasis
import com.openbank.tax.domain.returns.Periodicity
import com.openbank.tax.domain.returns.ReportingPeriod
import com.openbank.tax.domain.returns.ReturnCatalogue
import com.openbank.tax.domain.returns.ReturnDefinition
import com.openbank.tax.domain.returns.ReturnHistoryCursor
import com.openbank.tax.domain.returns.ReturnHistoryFilter
import com.openbank.tax.domain.returns.ReturnScope
import com.openbank.tax.domain.returns.ReturnStatus
import com.openbank.tax.domain.returns.StatutoryReturn
import com.openbank.tax.domain.returns.ValidationRule
import com.openbank.tax.infrastructure.returns.StatutoryReturnDeadlineScheduler
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class StatutoryReturnServiceTest {
    private val monthly = ReturnDefinition(
        code = "M-FUND",
        name = "monthly fund",
        scope = ReturnScope.FUND,
        periodicity = Periodicity.MONTH,
        deadlineDaysAfterPeriodEnd = 20,
        datapoints = listOf("units"),
        rules = listOf(ValidationRule.NonNegative("units-non-negative", listOf("units"))),
        legalBasis = "test",
    )
    private val quarterly = ReturnDefinition(
        code = "Q-CO",
        name = "quarterly company",
        scope = ReturnScope.COMPANY,
        periodicity = Periodicity.QUARTER,
        deadlineDaysAfterPeriodEnd = 30,
        datapoints = listOf("capital"),
        rules = emptyList(),
        legalBasis = "test",
    )
    private val catalogue = ReturnCatalogue("test-cat", 1, "XX", false, listOf(monthly, quarterly))

    // 25 Aug 2026: July has ended and its monthly deadline (20 Aug) has passed; Q2's (30 Jul) too.
    private val clock = Clock.fixed(Instant.parse("2026-08-25T09:00:00Z"), ZoneOffset.UTC)

    private class InMemoryRepo :
        StatutoryReturnRepository,
        StatutoryReturnHistoryRepository {
        val rows = linkedMapOf<UUID, StatutoryReturn>()
        override suspend fun insert(statutoryReturn: StatutoryReturn) = statutoryReturn.also { rows[it.id] = it }
        override suspend fun findReturn(id: UUID) = rows[id]
        override suspend fun latestRevision(
            catalogueId: String,
            returnCode: String,
            entityId: String,
            period: ReportingPeriod,
        ) = rows.values.filter {
            it.catalogueId == catalogueId &&
                it.returnCode == returnCode &&
                it.entityId == entityId &&
                it.period == period
        }
            .maxByOrNull { it.revision }
        override suspend fun history(filter: ReturnHistoryFilter, after: ReturnHistoryCursor?, limit: Int) =
            error("the deadline check reads headers only")
        override suspend fun allHeaders() = rows.values.toList()
        override suspend fun revisions(
            catalogueId: String,
            returnCode: String,
            entityId: String,
            period: ReportingPeriod,
        ) = error("the deadline check reads headers only")
        override suspend fun save(statutoryReturn: StatutoryReturn, expectedVersion: Long): StatutoryReturn {
            check(rows.getValue(statutoryReturn.id).version == expectedVersion) { "stale" }
            rows[statutoryReturn.id] = statutoryReturn
            return statutoryReturn
        }
    }

    private class FixedData(var values: Map<String, BigDecimal>?) : ReturnDataPort {
        override val available = values != null
        override suspend fun fetch(
            catalogue: ReturnCatalogue,
            definition: ReturnDefinition,
            entityId: String,
            period: ReportingPeriod,
        ) = ReturnAssemblyData(values ?: throw ReturnDataUnavailableException("unbound"))
    }

    private val repo = InMemoryRepo()
    private val data = FixedData(mapOf("units" to BigDecimal("100")))

    private fun service(
        start: LocalDate? = LocalDate.of(2026, 8, 1),
        d: ReturnDataPort = data,
        fundIds: List<String> = listOf("fund-a", "fund-b"),
    ) = StatutoryReturnService(
        catalogues = object : ReturnCatalogueSource {
            override fun catalogues() = listOf(catalogue)
        },
        data = d,
        repository = repo,
        entities = ReportingEntities("company", fundIds, start),
        accountingClock = AccountingClock.bank(clock),
        clock = clock,
    )

    private fun deadlines(
        start: LocalDate? = LocalDate.of(2026, 8, 1),
        fundIds: List<String> = listOf("fund-a", "fund-b"),
        booksOpened: Map<String, Map<String, LocalDate>> = emptyMap(),
        source: ReturnCatalogue = catalogue,
    ) = StatutoryDeadlineService(
        catalogues = object : ReturnCatalogueSource {
            override fun catalogues() = listOf(source)
        },
        history = repo,
        entities = ReportingEntities("company", fundIds, start, booksOpened = booksOpened),
        accountingClock = AccountingClock.bank(clock),
    )

    @Test
    fun `assemble, approve by a second person, submit`(): Unit = runBlocking {
        val svc = service()
        val assembled = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThat(assembled.revision).isEqualTo(1)
        val approved = svc.approve(assembled.id, "checker")
        val submitted = svc.submit(approved.id, "REF-1", "checker")
        assertThat(submitted.status).isEqualTo(ReturnStatus.SUBMITTED)
        assertThat(repo.rows.getValue(assembled.id).submissionReference).isEqualTo("REF-1")
    }

    @Test
    fun `the assembler cannot approve through the service`(): Unit = runBlocking {
        val svc = service()
        val assembled = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThatThrownBy {
            runBlocking { svc.approve(assembled.id, "maker") }
        }.isInstanceOf(TaxConflictException::class.java)
        assertThat(repo.rows.getValue(assembled.id).status).isEqualTo(ReturnStatus.ASSEMBLED)
    }

    @Test
    fun `a running period cannot be assembled`(): Unit = runBlocking {
        assertThatThrownBy { runBlocking { service().assemble("test-cat", "M-FUND", "fund-a", "2026-08", "maker") } }
            .isInstanceOf(TaxConflictException::class.java).hasMessageContaining("has not ended")
    }

    @Test
    fun `an undeclared entity or a company code against a fund return is refused`(): Unit = runBlocking {
        assertThatThrownBy { runBlocking { service().assemble("test-cat", "M-FUND", "company", "2026-07", "maker") } }
            .isInstanceOf(TaxValidationException::class.java)
    }

    @Test
    fun `an unbound data source refuses instead of filing zeroes`(): Unit = runBlocking {
        assertThatThrownBy {
            runBlocking { service(d = FixedData(null)).assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker") }
        }
            .isInstanceOf(ReturnDataUnavailableException::class.java)
        assertThat(repo.rows).isEmpty()
    }

    @Test
    fun `an open revision blocks re-assembly, a submitted one allows a correction revision`(): Unit = runBlocking {
        val svc = service()
        val first = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThatThrownBy { runBlocking { svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker") } }
            .isInstanceOf(TaxConflictException::class.java).hasMessageContaining("revision 1")
        svc.submit(svc.approve(first.id, "checker").id, "REF-1", "checker")
        val correction = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThat(correction.revision).isEqualTo(2)
    }

    @Test
    fun `breaches count never-assembled returns from the reporting start`(): Unit = runBlocking {
        val breaches = deadlines(start = LocalDate.of(2026, 6, 30)).breaches()
        // M-FUND: June (due 20 Jul) and July (due 20 Aug) x 2 funds; Q-CO: Q2 (due 30 Jul) x company.
        assertThat(
            breaches.map {
                "${it.returnCode}/${it.entityId}/${it.period}/${it.kind}"
            },
        ).containsExactlyInAnyOrder(
            "M-FUND/fund-a/2026-06/NOT_ASSEMBLED",
            "M-FUND/fund-a/2026-07/NOT_ASSEMBLED",
            "M-FUND/fund-b/2026-06/NOT_ASSEMBLED",
            "M-FUND/fund-b/2026-07/NOT_ASSEMBLED",
            "Q-CO/company/2026-Q2/NOT_ASSEMBLED",
        )
    }

    @Test
    fun `an on-demand return is never expected, so no un-named day is NOT_ASSEMBLED`(): Unit = runBlocking {
        val onDemand = ReturnDefinition(
            code = "D-EVENT",
            name = "on demand",
            scope = ReturnScope.COMPANY,
            periodicity = Periodicity.DAY,
            deadlineDaysAfterPeriodEnd = 3,
            datapoints = listOf("units"),
            rules = emptyList(),
            legalBasis = "test",
            deadlineBasis = DeadlineBasis.WORKING_DAYS,
            onDemand = true,
        )
        val source = ReturnCatalogue("ev", 1, "XX", false, listOf(onDemand))
        val check = deadlines(start = LocalDate.of(2026, 6, 30), fundIds = emptyList(), source = source)
        val svc = StatutoryReturnService(
            catalogues = object : ReturnCatalogueSource {
                override fun catalogues() = listOf(source)
            },
            data = data,
            repository = repo,
            entities = ReportingEntities("company", emptyList(), LocalDate.of(2026, 6, 30)),
            accountingClock = AccountingClock.bank(clock),
            clock = clock,
        )
        assertThat(check.breaches()).isEmpty()
        // A stored revision of a named day still breaches once its working-day deadline passes.
        svc.assemble("ev", "D-EVENT", "company", "2026-08-14", "maker")
        assertThat(check.breaches().map { "${it.period}/${it.dueDate}/${it.kind}" })
            .containsExactly("2026-08-14/2026-08-19/NOT_SUBMITTED")
    }

    @Test
    fun `the onStored hook runs only after the return validated and was stored`(): Unit = runBlocking {
        val seen = mutableListOf<UUID>()
        val hooked = object : ReturnDataPort {
            var units = BigDecimal("-1")
            override val available = true
            override suspend fun fetch(
                catalogue: ReturnCatalogue,
                definition: ReturnDefinition,
                entityId: String,
                period: ReportingPeriod,
            ) = ReturnAssemblyData(mapOf("units" to units), onStored = {
                assertThat(repo.rows).containsKey(it.id)
                seen += it.id
            })
        }
        val svc = service(d = hooked)
        assertThatThrownBy { runBlocking { svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker") } }
            .isInstanceOf(com.openbank.tax.domain.returns.ReturnValidationException::class.java)
        assertThat(seen).isEmpty()
        hooked.units = BigDecimal("5")
        val stored = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThat(seen).containsExactly(stored.id)
    }

    @Test
    fun `a return with no filing obligation is never a breach, stored and overdue or not`(): Unit = runBlocking {
        val dryRun = ReturnDefinition(
            code = "D-TEST",
            name = "dry run",
            scope = ReturnScope.COMPANY,
            periodicity = Periodicity.DAY,
            deadlineDaysAfterPeriodEnd = 3,
            datapoints = listOf("units"),
            rules = emptyList(),
            legalBasis = "test",
            deadlineBasis = DeadlineBasis.WORKING_DAYS,
            onDemand = true,
            filingObligation = false,
        )
        val source = ReturnCatalogue("ev", 1, "XX", false, listOf(dryRun))
        val check = deadlines(start = LocalDate.of(2026, 6, 30), fundIds = emptyList(), source = source)
        val svc = StatutoryReturnService(
            catalogues = object : ReturnCatalogueSource {
                override fun catalogues() = listOf(source)
            },
            data = data,
            repository = repo,
            entities = ReportingEntities("company", emptyList(), LocalDate.of(2026, 6, 30)),
            accountingClock = AccountingClock.bank(clock),
            clock = clock,
        )
        svc.assemble("ev", "D-TEST", "company", "2026-08-14", "maker")
        assertThat(check.breaches()).isEmpty()
    }

    @Test
    fun `an assembled but unsubmitted return past its deadline is a breach until submitted`(): Unit = runBlocking {
        val svc = service()
        val ret = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThat(deadlines().breaches().map { it.kind }).containsExactly(BreachKind.NOT_SUBMITTED)
        svc.submit(svc.approve(ret.id, "checker").id, "REF", "checker")
        assertThat(deadlines().breaches()).isEmpty()
    }

    @Test
    fun `an overdue correction remains a breach after an earlier revision was submitted`(): Unit = runBlocking {
        val svc = service()
        val original = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        svc.submit(svc.approve(original.id, "checker").id, "REF-1", "checker")
        val correction = svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
        assertThat(deadlines().breaches().map { "${it.period}/${it.kind}" })
            .containsExactly("2026-07/NOT_SUBMITTED")
        svc.submit(svc.approve(correction.id, "checker").id, "REF-2", "checker")
        assertThat(deadlines().breaches()).isEmpty()
    }

    @Test
    fun `missing reporting start or fund roster refuses deadline status instead of zero`(): Unit = runBlocking {
        assertThatThrownBy { runBlocking { deadlines(start = null).breaches() } }
            .isInstanceOf(ReturnDataUnavailableException::class.java)
            .hasMessageContaining("reporting start")
        assertThatThrownBy { runBlocking { deadlines(fundIds = emptyList()).breaches() } }
            .isInstanceOf(ReturnDataUnavailableException::class.java)
            .hasMessageContaining("fund roster")
    }

    @Test
    fun `an undeclared fund roster still reports company breaches and names the fund return`(): Unit = runBlocking {
        val status = deadlines(start = LocalDate.of(2026, 6, 30), fundIds = emptyList()).deadlineStatus()
        assertThat(status.breaches.map { "${it.returnCode}/${it.period}/${it.kind}" })
            .containsExactly("Q-CO/2026-Q2/NOT_ASSEMBLED")
        assertThat(status.unchecked)
            .containsExactly(UncheckedReturn("test-cat", "M-FUND", UncheckedReason.FUND_ROSTER_NOT_DECLARED))
    }

    @Test
    fun `without a reporting start a stored overdue return is still reported and nothing is called checked`(): Unit =
        runBlocking {
            val svc = service(start = null)
            svc.assemble("test-cat", "M-FUND", "fund-a", "2026-07", "maker")
            val status = deadlines(start = null).deadlineStatus()
            assertThat(status.breaches.map { it.kind }).containsExactly(BreachKind.NOT_SUBMITTED)
            assertThat(status.unchecked.map { it.returnCode to it.reason }).containsExactly(
                "M-FUND" to UncheckedReason.REPORTING_START_NOT_DECLARED,
                "Q-CO" to UncheckedReason.REPORTING_START_NOT_DECLARED,
            )
        }

    @Test
    fun `a declared configuration leaves nothing unchecked and agrees with the breach list`(): Unit = runBlocking {
        val check = deadlines(start = LocalDate.of(2026, 6, 30))
        val status = check.deadlineStatus()
        assertThat(status.unchecked).isEmpty()
        assertThat(status.breaches).hasSize(5).isEqualTo(check.breaches())
    }

    @Test
    fun `a return from the company books is owed from the day they open, the others from the reporting start`(): Unit =
        runBlocking {
            val opened = mapOf("test-cat" to mapOf("Q-CO" to LocalDate.of(2026, 7, 1)))
            val status = deadlines(start = LocalDate.of(2026, 6, 30), booksOpened = opened).deadlineStatus()
            assertThat(status.breaches.map { it.returnCode }.distinct()).containsExactly("M-FUND")
            assertThat(status.breaches.map { it.period }.distinct()).containsExactlyInAnyOrder("2026-07", "2026-06")
            assertThat(status.unchecked).isEmpty()
        }

    @Test
    fun `a working-day feed with no start is not live, so it is neither overdue nor unchecked`() {
        val feed =
            ReturnCatalogue("feed", 1, "XX", false, listOf(quarterly.copy(periodicity = Periodicity.WORKING_DAY)))
        val entities = ReportingEntities("company", emptyList(), null)
        assertThat(entities.uncheckedReason(feed, ReturnScope.COMPANY)).isNull()
        assertThat(entities.uncheckedReason(catalogue, ReturnScope.COMPANY))
            .isEqualTo(UncheckedReason.REPORTING_START_NOT_DECLARED)
    }

    @Test
    fun `the scheduler publishes the breach count to the gauge`(): Unit = runBlocking {
        var published = -1
        val metrics = object : StatutoryReturnMetricsPort {
            override fun recordBreaches(count: Int) {
                published = count
            }
        }
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val domainMetrics = mockk<DomainMetrics> {
            every { registerWorkflowLiveness(any(), any()) } returns liveness
        }
        StatutoryReturnDeadlineScheduler(
            deadlines(start = LocalDate.of(2026, 6, 30)),
            metrics,
            domainMetrics,
            SimpleMeterRegistry(),
        ).also { it.registerLiveness() }
            .refresh()
        assertThat(published).isEqualTo(5)
    }

    @Test
    fun `the scheduler is skipped as unconfigured without reporting configuration`(): Unit = runBlocking {
        var published = -1
        val metrics = object : StatutoryReturnMetricsPort {
            override fun recordBreaches(count: Int) {
                published = count
            }
        }
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val domainMetrics = mockk<DomainMetrics> {
            every { registerWorkflowLiveness(any(), any()) } returns liveness
        }
        val registry = SimpleMeterRegistry()
        val scheduler = StatutoryReturnDeadlineScheduler(
            deadlines(start = null),
            metrics,
            domainMetrics,
            registry,
        ).also { it.registerLiveness() }

        scheduler.refresh()

        // Skipped, not failed: no zero breach count, no success, and the unconfigured flag says why.
        assertThat(published).isEqualTo(-1)
        assertThat(registry.find("openbank_workflow_unconfigured").gauge()?.value()).isEqualTo(1.0)
        verify(exactly = 0) { liveness.recordSuccess() }
    }
}
