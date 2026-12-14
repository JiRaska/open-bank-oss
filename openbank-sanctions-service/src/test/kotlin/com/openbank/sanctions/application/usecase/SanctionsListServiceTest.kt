// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.application.usecase

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.sanctions.application.port.out.ListImportResult
import com.openbank.sanctions.application.port.out.SanctionsChangePublisher
import com.openbank.sanctions.application.port.out.SanctionsPublicationOutcome
import com.openbank.sanctions.application.port.out.SanctionsPublicationPermit
import com.openbank.sanctions.domain.model.SanctionsList
import com.openbank.sanctions.domain.model.SanctionsListType
import com.openbank.sanctions.domain.model.UpdateSanctionsListRequest
import com.openbank.sanctions.infrastructure.persistence.repository.SanctionsImportPublicationFence
import com.openbank.sanctions.infrastructure.persistence.repository.SanctionsListRepositoryImpl
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID

/**
 * Covers cron validation branches, the refresh/refreshAll fan-out, and the scheduled-refresh
 * due-check — all pure/mockable logic that does not require a real datasource.
 */
class SanctionsListServiceTest {

    private val repo = mockk<SanctionsListRepositoryImpl>()
    private val importer = mockk<SanctionsImportService>()
    private val clock = Clock.fixed(Instant.parse("2024-01-15T12:00:00Z"), ZoneOffset.UTC)
    private val publisher = mockk<SanctionsChangePublisher> {
        coEvery { publishPending(any(), any()) } returns SanctionsPublicationOutcome.NO_CHANGES
    }
    private val service = SanctionsListService(repo, importer, clock, publisher)

    // ──── listAll / getById ─────────────────────────────────────────────────

    @Test
    fun `listAll delegates to repo`(): Unit = runBlocking {
        val expected = listOf(sampleList())
        coEvery { repo.listSanctionsLists() } returns expected

        assertThat(service.listAll()).isEqualTo(expected)
    }

    @Test
    fun `getById delegates to repo`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val expected = sampleList(id = id)
        coEvery { repo.findSanctionsListById(id) } returns expected

        assertThat(service.getById(id)).isEqualTo(expected)
    }

    // ──── update — cron validation ──────────────────────────────────────────

    @Test
    fun `update normalizes cronDays and trims sourceUrl`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val expected = sampleList(id = id)
        coEvery {
            repo.updateSanctionsList(id, true, "https://example.com/feed", 6, 30, "MON,TUE")
        } returns expected

        val result = service.update(
            id,
            UpdateSanctionsListRequest(
                enabled = true,
                sourceUrl = "  https://example.com/feed  ",
                cronHour = 6,
                cronMinute = 30,
                cronDays = " mon,, tue,mon ",
            ),
        )

        assertThat(result).isEqualTo(expected)
        coVerify { repo.updateSanctionsList(id, true, "https://example.com/feed", 6, 30, "MON,TUE") }
    }

    @Test
    fun `update maps blank sourceUrl to null`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        coEvery { repo.updateSanctionsList(id, null, null, null, null, null) } returns sampleList(id = id)

        service.update(id, UpdateSanctionsListRequest(null, "   ", null, null, null))

        coVerify { repo.updateSanctionsList(id, null, null, null, null, null) }
    }

    @Test
    fun `update returns null when repo finds nothing`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        coEvery { repo.updateSanctionsList(id, null, null, null, null, null) } returns null

        assertThat(service.update(id, UpdateSanctionsListRequest(null, null, null, null, null))).isNull()
    }

    @Test
    fun `update rejects cronHour out of range`(): Unit = runBlocking {
        val id = UUID.randomUUID()

        assertThatThrownBy {
            runBlocking { service.update(id, UpdateSanctionsListRequest(null, null, 24, null, null)) }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("cronHour must be between 0 and 23")
    }

    @Test
    fun `update rejects cronMinute out of range`(): Unit = runBlocking {
        val id = UUID.randomUUID()

        assertThatThrownBy {
            runBlocking { service.update(id, UpdateSanctionsListRequest(null, null, null, 60, null)) }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("cronMinute must be between 0 and 59")
    }

    @Test
    fun `update rejects unsupported cronDays token`(): Unit = runBlocking {
        val id = UUID.randomUUID()

        assertThatThrownBy {
            runBlocking { service.update(id, UpdateSanctionsListRequest(null, null, null, null, "FUNDAY")) }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("cronDays contains unsupported day value")
    }

    @Test
    fun `update rejects cronDays that normalizes to empty`(): Unit = runBlocking {
        val id = UUID.randomUUID()

        assertThatThrownBy {
            runBlocking { service.update(id, UpdateSanctionsListRequest(null, null, null, null, " , , ")) }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("cronDays must contain at least one valid day")
    }

    @Test
    fun `update allows null cronDays (no change)`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        coEvery { repo.updateSanctionsList(id, null, null, null, null, null) } returns sampleList(id = id)

        service.update(id, UpdateSanctionsListRequest(null, null, null, null, null))

        coVerify { repo.updateSanctionsList(id, null, null, null, null, null) }
    }

    // ──── refresh ────────────────────────────────────────────────────────────

    @Test
    fun `refresh throws NotFoundException when list is unknown`(): Unit = runBlocking {
        coEvery { repo.findByListType("OFAC_SDN") } returns null

        assertThatThrownBy {
            runBlocking { service.refresh("OFAC_SDN") }
        }.isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `refresh uses importer count when import succeeds`(): Unit = runBlocking {
        val list = sampleList(listType = "OFAC_SDN", sourceUrl = "https://example.com/sdn.xml")
        coEvery { repo.findByListType("OFAC_SDN") } returns list
        coEvery { importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml") } returns
            ListImportResult.imported(42)
        coEvery { repo.markUpdated("OFAC_SDN", 42) } returns list.copy(lastEntryCount = 42)

        val result = service.refresh("OFAC_SDN")

        assertThat(result.lastEntryCount).isEqualTo(42)
        coVerify { repo.markUpdated("OFAC_SDN", 42) }
    }

    @Test
    fun `refresh falls back to stored count when importer returns zero`(): Unit = runBlocking {
        val list = sampleList(listType = "FATF_HIGH_RISK", lastEntryCount = 7)
        coEvery { repo.findByListType("FATF_HIGH_RISK") } returns list
        coEvery { importer.importList(SanctionsListType.FATF_HIGH_RISK, any()) } returns
            ListImportResult.skippedNotEntityBased("FATF is country-risk")
        coEvery { repo.markUpdated("FATF_HIGH_RISK", 7) } returns list

        service.refresh("FATF_HIGH_RISK")

        coVerify { repo.markUpdated("FATF_HIGH_RISK", 7) }
    }

    @Test
    fun `refresh falls back to zero when stored count is null and importer returns zero`(): Unit = runBlocking {
        val list = sampleList(listType = "FATF_HIGH_RISK", lastEntryCount = null)
        coEvery { repo.findByListType("FATF_HIGH_RISK") } returns list
        coEvery { importer.importList(SanctionsListType.FATF_HIGH_RISK, any()) } returns
            ListImportResult.skippedNotEntityBased("FATF is country-risk")
        coEvery { repo.markUpdated("FATF_HIGH_RISK", 0) } returns list

        service.refresh("FATF_HIGH_RISK")

        coVerify { repo.markUpdated("FATF_HIGH_RISK", 0) }
    }

    @Test
    fun `refresh uses stored count directly for an unrecognized listType enum`(): Unit = runBlocking {
        val list = sampleList(listType = "NOT_A_REAL_TYPE", lastEntryCount = 3)
        coEvery { repo.findByListType("NOT_A_REAL_TYPE") } returns list
        coEvery { repo.markUpdated("NOT_A_REAL_TYPE", 3) } returns list

        service.refresh("NOT_A_REAL_TYPE")

        coVerify(exactly = 0) { importer.importList(any(), any()) }
        coVerify { repo.markUpdated("NOT_A_REAL_TYPE", 3) }
    }

    @Test
    fun `refresh throws IllegalStateException when markUpdated fails to persist`(): Unit = runBlocking {
        val list = sampleList(listType = "OFAC_SDN")
        coEvery { repo.findByListType("OFAC_SDN") } returns list
        coEvery { importer.importList(SanctionsListType.OFAC_SDN, any()) } returns ListImportResult.imported(5)
        coEvery { repo.markUpdated("OFAC_SDN", 5) } returns null

        assertThatThrownBy {
            runBlocking { service.refresh("OFAC_SDN") }
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Failed to persist sanctions list refresh")
    }

    // ──── requestRefreshAll (#9048) ─────────────────────────────────────────

    @Test
    fun `requestRefreshAll flags enabled lists via repo and returns the count`(): Unit = runBlocking {
        coEvery { repo.requestRefreshAll() } returns 5

        assertThat(service.requestRefreshAll()).isEqualTo(5)
        coVerify { repo.requestRefreshAll() }
        // The endpoint must never touch the importer — the imports belong to the scheduler.
        coVerify(exactly = 0) { importer.importList(any(), any()) }
    }

    @Test
    fun `requestRefreshAllLegacy flags and returns the enabled lists for the v1 shape`(): Unit = runBlocking {
        val enabled = sampleList(listType = "OFAC_SDN", enabled = true)
        coEvery { repo.requestRefreshAll() } returns 1
        coEvery { repo.listSanctionsLists() } returns listOf(enabled, sampleList(enabled = false))

        val result = service.requestRefreshAllLegacy()

        assertThat(result).containsExactly(enabled)
        coVerify { repo.requestRefreshAll() }
        coVerify(exactly = 0) { importer.importList(any(), any()) }
    }

    // ──── scheduledRefresh ──────────────────────────────────────────────────

    @Test
    fun `scheduledRefresh refreshes a flagged list even outside its cron window`(): Unit = runBlocking {
        // clock fixed at 2024-01-15T12:00:00Z (Monday) but this list's cron says 06:00 — without
        // the #9048 flag it would NOT be due. The refresh-requested flag makes it due.
        val flagged = sampleList(
            listType = "OFAC_SDN",
            sourceUrl = "https://example.com/sdn.xml",
            cronHour = 6,
            cronMinute = 0,
        ).copy(refreshRequestedAt = Instant.parse("2024-01-15T11:58:00Z"))
        coEvery { repo.listSanctionsLists() } returns listOf(flagged)
        coEvery { repo.findByListType("OFAC_SDN") } returns flagged
        coEvery {
            importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml")
        } returns ListImportResult.imported(9)
        coEvery { repo.markUpdated("OFAC_SDN", 9) } returns flagged.copy(lastEntryCount = 9)

        service.scheduledRefresh()

        coVerify { importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml") }
        // markUpdated is also what clears the flag (repo side), so the list is not re-imported
        // on every subsequent tick.
        coVerify { repo.markUpdated("OFAC_SDN", 9) }
    }

    @Test
    fun `scheduledRefresh does not refresh a disabled list even when flagged`(): Unit = runBlocking {
        val flaggedDisabled = sampleList(listType = "OFAC_SDN", enabled = false)
            .copy(refreshRequestedAt = Instant.parse("2024-01-15T11:58:00Z"))
        coEvery { repo.listSanctionsLists() } returns listOf(flaggedDisabled)

        service.scheduledRefresh()

        coVerify(exactly = 0) { importer.importList(any(), any()) }
        coVerify(exactly = 1) { publisher.publishPending(flaggedDisabled.id, SanctionsListType.OFAC_SDN) }
    }

    @Test
    fun `scheduledRefresh skips lists whose cron schedule does not match now`(): Unit = runBlocking {
        // clock fixed at 2024-01-15T12:00:00Z (a Monday, UTC); list scheduled for hour 6 never matches
        val notDue = sampleList(
            listType = "OFAC_SDN",
            cronHour = 6,
            cronMinute = 0,
            cronDays = "MON,TUE,WED,THU,FRI",
        )
        coEvery { repo.listSanctionsLists() } returns listOf(notDue)

        service.scheduledRefresh()

        coVerify(exactly = 0) { repo.findByListType(any()) }
        coVerify(exactly = 0) { importer.importList(any(), any()) }
    }

    @Test
    fun `scheduledRefresh imports a due list via the real importer and persists the count`(): Unit = runBlocking {
        // clock fixed at 2024-01-15T12:00:00Z (a Monday, UTC) — matches this list's cron exactly
        val due = sampleList(
            listType = "OFAC_SDN",
            sourceUrl = "https://example.com/sdn.xml",
            cronHour = 12,
            cronMinute = 0,
            cronDays = "MON,TUE,WED,THU,FRI",
        )
        coEvery { repo.listSanctionsLists() } returns listOf(due)
        coEvery { repo.findByListType("OFAC_SDN") } returns due
        coEvery { importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml") } returns
            ListImportResult.imported(123)
        coEvery { repo.markUpdated("OFAC_SDN", 123) } returns due.copy(lastEntryCount = 123)

        service.scheduledRefresh()

        coVerify { importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml") }
        coVerify { repo.markUpdated("OFAC_SDN", 123) }
    }

    @Test
    fun `scheduledRefresh logs and continues when one due list fails to refresh`(): Unit = runBlocking {
        val failing = sampleList(listType = "OFAC_SDN", cronHour = 12, cronMinute = 0)
        val healthy = sampleList(listType = "EU_CONSOLIDATED", cronHour = 12, cronMinute = 0)
        coEvery { repo.listSanctionsLists() } returns listOf(failing, healthy)
        coEvery { repo.findByListType("OFAC_SDN") } returns failing
        coEvery { importer.importList(SanctionsListType.OFAC_SDN, any()) } throws
            IllegalStateException("boom")
        coEvery { repo.findByListType("EU_CONSOLIDATED") } returns healthy
        coEvery { importer.importList(SanctionsListType.EU_CONSOLIDATED, any()) } returns ListImportResult.imported(5)
        coEvery { repo.markUpdated("EU_CONSOLIDATED", 5) } returns healthy.copy(lastEntryCount = 5)

        service.scheduledRefresh()

        coVerify { repo.markUpdated("EU_CONSOLIDATED", 5) }
        coVerify(exactly = 0) { repo.markUpdated("OFAC_SDN", any()) }
    }

    // ──── scheduledRefresh — the same-minute de-duplication is zone-consistent (#2963) ─────────
    //
    // These two are the falsifying pair for the ZoneId.systemDefault() removal. They FORCE the JVM
    // default zone to Europe/Prague, because the defect was invisible on a UTC host — and the
    // production container is UTC, which is why nothing ever caught it. `now` comes from the
    // injected clock (UTC here); `lastRunAt` used to come from the host default. On a +01:00 host
    // the comparison was wrong in both directions, so the two tests below assert both. Each fails
    // against the pre-#2963 code and passes after it; neither can pass by accident, since the
    // assertion is on whether the importer ran at all.
    //
    // The default zone is restored in a finally block — leaving it set would silently retune every
    // later test in this JVM.

    private fun <T> withDefaultZone(zone: String, body: () -> T): T {
        val previous = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        return try {
            body()
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `scheduledRefresh skips a list already refreshed this minute even off-UTC`() {
        withDefaultZone("Europe/Prague") {
            runBlocking {
                // clock is fixed at 2024-01-15T12:00:00Z; this list is due at 12:00 and ALREADY ran
                // at exactly that instant, so the same-minute guard must suppress it. Read in the
                // host default the last run reads 13:00 local, which does not equal 12:00 UTC, and
                // the guard used to conclude the list had never run.
                val due = sampleList(
                    listType = "OFAC_SDN",
                    sourceUrl = "https://example.com/sdn.xml",
                    cronHour = 12,
                    cronMinute = 0,
                ).copy(lastUpdatedAt = Instant.parse("2024-01-15T12:00:00Z"))
                coEvery { repo.listSanctionsLists() } returns listOf(due)
                // The refresh path is fully stubbed so that a wrongly-due list would SUCCEED. Left
                // unstubbed, mockk throws inside refresh(), scheduledRefresh() swallows it, and
                // `importList` is never reached — so the assertion below would hold for the wrong
                // reason and pass against the very code it exists to reject.
                coEvery { repo.findByListType("OFAC_SDN") } returns due
                coEvery {
                    importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml")
                } returns ListImportResult.imported(7)
                coEvery { repo.markUpdated("OFAC_SDN", 7) } returns due.copy(lastEntryCount = 7)

                service.scheduledRefresh()

                coVerify(exactly = 0) { importer.importList(any(), any()) }
            }
        }
    }

    @Test
    fun `scheduledRefresh still refreshes when the previous run was an hour earlier off-UTC`() {
        withDefaultZone("Europe/Prague") {
            runBlocking {
                // Previous run at 11:00Z is a DIFFERENT minute from now (12:00Z), so the list is
                // due. Read in the host default 11:00Z is 12:00 local — which the old comparison
                // matched against 12:00 UTC and used to skip a refresh that was genuinely owed.
                val due = sampleList(
                    listType = "OFAC_SDN",
                    sourceUrl = "https://example.com/sdn.xml",
                    cronHour = 12,
                    cronMinute = 0,
                ).copy(lastUpdatedAt = Instant.parse("2024-01-15T11:00:00Z"))
                coEvery { repo.listSanctionsLists() } returns listOf(due)
                coEvery { repo.findByListType("OFAC_SDN") } returns due
                coEvery {
                    importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml")
                } returns ListImportResult.imported(7)
                coEvery { repo.markUpdated("OFAC_SDN", 7) } returns due.copy(lastEntryCount = 7)

                service.scheduledRefresh()

                coVerify { importer.importList(SanctionsListType.OFAC_SDN, "https://example.com/sdn.xml") }
            }
        }
    }

    @Test
    fun `scheduled tick recovers pending publication outside the import cron`(): Unit = runBlocking {
        val list = sampleList(cronHour = 6)
        coEvery { repo.listSanctionsLists() } returns listOf(list)

        service.scheduledRefresh()

        coVerify(exactly = 1) { publisher.publishPending(list.id, SanctionsListType.OFAC_SDN) }
        coVerify(exactly = 0) { importer.importList(any(), any()) }
    }

    @Test
    fun `refresh failure stays unhealthy during idle ticks and clears after confirmed refresh`(): Unit = runBlocking {
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val due = sampleList(cronHour = 12)
        val idle = due.copy(cronHour = 6)
        coEvery { repo.listSanctionsLists() } returnsMany listOf(listOf(due), listOf(idle), listOf(due))
        coEvery { repo.findByListType(due.listType) } returns due
        coEvery { importer.importList(any(), any()) } returnsMany listOf(
            ListImportResult.failedKeptExisting("source unavailable"),
            ListImportResult.imported(5),
        )
        coEvery { repo.markUpdated(due.listType, any()) } returns due
        val scheduler = serviceWithLiveness(liveness)

        repeat(3) { scheduler.scheduledRefresh() }

        verify(exactly = 2) {
            liveness.recordRun(succeeded = 0, failedByReason = mapOf("refresh" to 1, "publication" to 0))
        }
        verify(exactly = 1) {
            liveness.recordRun(succeeded = 1, failedByReason = mapOf("refresh" to 0, "publication" to 0))
        }
    }

    @Test
    fun `withheld and deferred publications have no completed work until publication succeeds`(): Unit = runBlocking {
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val idle = sampleList(cronHour = 6)
        coEvery { repo.listSanctionsLists() } returns listOf(idle)
        coEvery { publisher.publishPending(idle.id, any()) } returnsMany listOf(
            SanctionsPublicationOutcome.WITHHELD,
            SanctionsPublicationOutcome.DEFERRED,
            SanctionsPublicationOutcome.PUBLISHED,
            SanctionsPublicationOutcome.NO_CHANGES,
        )
        val scheduler = serviceWithLiveness(liveness)

        repeat(4) { scheduler.scheduledRefresh() }

        verify(exactly = 2) {
            liveness.recordRun(succeeded = 0, failedByReason = mapOf("refresh" to 0, "publication" to 1))
        }
        verify(exactly = 1) {
            liveness.recordRun(succeeded = 1, failedByReason = mapOf("refresh" to 0, "publication" to 0))
        }
        verify(exactly = 1) {
            liveness.recordRun(succeeded = 0, failedByReason = mapOf("refresh" to 0, "publication" to 0))
        }
    }

    @Test
    fun `committed publication clears its debt even when refresh metadata fails`(): Unit = runBlocking {
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val due = sampleList(cronHour = 12)
        val idle = due.copy(cronHour = 6)
        coEvery { repo.listSanctionsLists() } returnsMany listOf(listOf(idle), listOf(due), listOf(idle))
        coEvery { repo.findByListType(due.listType) } returns due
        coEvery { importer.importList(any(), any()) } returns ListImportResult.imported(5)
        coEvery { publisher.publishPending(due.id, any()) } returnsMany listOf(
            SanctionsPublicationOutcome.WITHHELD,
            SanctionsPublicationOutcome.PUBLISHED,
            SanctionsPublicationOutcome.NO_CHANGES,
        )
        coEvery { repo.markUpdated(due.listType, 5) } throws IllegalStateException("metadata unavailable")
        val scheduler = serviceWithLiveness(liveness)

        repeat(3) { scheduler.scheduledRefresh() }

        verify(exactly = 1) {
            liveness.recordRun(succeeded = 0, failedByReason = mapOf("refresh" to 0, "publication" to 1))
        }
        verify(exactly = 1) {
            liveness.recordRun(succeeded = 1, failedByReason = mapOf("refresh" to 1, "publication" to 0))
        }
        verify(exactly = 1) {
            liveness.recordRun(succeeded = 0, failedByReason = mapOf("refresh" to 1, "publication" to 0))
        }
    }

    @Test
    fun `scheduled cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        val idle = sampleList(cronHour = 6)
        val cancelled = CancellationException("sweep cancelled")
        coEvery { repo.listSanctionsLists() } returns listOf(idle)
        coEvery { publisher.publishPending(idle.id, any()) } throws cancelled
        val scheduler = serviceWithLiveness(liveness)

        assertThat(runCatching { scheduler.scheduledRefresh() }.exceptionOrNull()).isSameAs(cancelled)

        verify { liveness wasNot Called }
    }

    private fun serviceWithLiveness(liveness: WorkflowLivenessRecorder): SanctionsListService {
        val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns liveness }
        return SanctionsListService(repo, importer, clock, publisher, metrics = metrics)
    }

    @Test
    fun `a failed import never publishes its partial journal`(): Unit = runBlocking {
        val list = sampleList(lastEntryCount = 10)
        coEvery { repo.findByListType(list.listType) } returns list
        coEvery { importer.importList(any(), any()) } returns ListImportResult.failedKeptExisting("fixture failure")
        coEvery { repo.markUpdated(list.listType, 10) } returns list

        service.refresh(list.listType)

        coVerify(exactly = 0) { publisher.publishPending(list.id, SanctionsListType.OFAC_SDN) }
    }

    @Test
    fun `refresh persists metadata before releasing its publication fence`(): Unit = runBlocking {
        val list = sampleList(lastEntryCount = 10)
        val fence = mockk<SanctionsImportPublicationFence>()
        var insideFence = false
        coEvery { fence.duringRefresh<SanctionsList>(SanctionsListType.OFAC_SDN, any(), any()) } coAnswers {
            insideFence = true
            try {
                thirdArg<suspend (SanctionsPublicationPermit) -> SanctionsList>()(
                    SanctionsPublicationPermit(SanctionsListType.OFAC_SDN),
                )
            } finally {
                insideFence = false
            }
        }
        coEvery { repo.findByListType(list.listType) } returns list
        coEvery { importer.importList(any(), any(), any()) } returns ListImportResult.imported(42)
        coEvery { publisher.publishFenced(list.id, SanctionsListType.OFAC_SDN, any()) } returns
            SanctionsPublicationOutcome.PUBLISHED
        coEvery { repo.markUpdatedFenced(list.listType, 42, any()) } coAnswers {
            assertThat(insideFence).isTrue()
            list.copy(lastEntryCount = 42)
        }

        val result = SanctionsListService(repo, importer, clock, publisher, fence).refresh(list.listType)

        assertThat(result.lastEntryCount).isEqualTo(42)
        assertThat(insideFence).isFalse()
    }

    @Test
    fun `queued failed refresh retains the count written by its predecessor`(): Unit = runBlocking {
        val older = sampleList(lastEntryCount = 10)
        val current = older.copy(lastEntryCount = 42)
        val fence = mockk<SanctionsImportPublicationFence>()
        coEvery { fence.duringRefresh<SanctionsList>(SanctionsListType.OFAC_SDN, any(), any()) } coAnswers {
            thirdArg<suspend (SanctionsPublicationPermit) -> SanctionsList>()(
                SanctionsPublicationPermit(SanctionsListType.OFAC_SDN),
            )
        }
        coEvery { repo.findByListType(older.listType) } returnsMany listOf(older, current)
        coEvery { importer.importList(any(), any(), any()) } returns ListImportResult.failedKeptExisting("fixture")
        coEvery { repo.markRetryPendingFenced(older.listType, any()) } returns current

        val result = SanctionsListService(repo, importer, clock, publisher, fence).refresh(older.listType)

        assertThat(result.lastEntryCount).isEqualTo(42)
        coVerify(exactly = 1) { repo.markRetryPendingFenced(older.listType, any()) }
        coVerify(exactly = 0) { publisher.publishFenced(current.id, SanctionsListType.OFAC_SDN, any()) }
    }

    @Test
    fun `non importing outcomes cannot complete an inherited partial refresh`(): Unit = runBlocking {
        for ((type, outcome) in listOf(
            SanctionsListType.EU_CONSOLIDATED to ListImportResult.seedFallback("sample entries"),
            SanctionsListType.FATF_HIGH_RISK to ListImportResult.skippedNotEntityBased("country risk"),
        )) {
            val list = sampleList(listType = type.name, lastEntryCount = 12)
            val fence = mockk<SanctionsImportPublicationFence>()
            coEvery { fence.duringRefresh<SanctionsList>(type, any(), any()) } coAnswers {
                thirdArg<suspend (SanctionsPublicationPermit) -> SanctionsList>()(
                    SanctionsPublicationPermit(type, inheritedIncomplete = true),
                )
            }
            coEvery { repo.findByListType(list.listType) } returns list
            coEvery { importer.importList(type, list.sourceUrl, any()) } returns outcome
            coEvery { repo.markRetryPendingFenced(list.listType, any()) } returns list

            SanctionsListService(repo, importer, clock, publisher, fence).refresh(list.listType)

            coVerify(exactly = 1) { repo.markRetryPendingFenced(list.listType, any()) }
            coVerify(exactly = 0) { publisher.publishFenced(list.id, type, any()) }
            coVerify(exactly = 0) { repo.markUpdatedFenced(list.listType, any(), any()) }
        }
    }

    @Test
    fun `publication failure does not mark refresh completed`() {
        val list = sampleList()
        coEvery { repo.findByListType(list.listType) } returns list
        coEvery { importer.importList(any(), any()) } returns ListImportResult.imported(10)
        coEvery { publisher.publishPending(any(), any()) } throws IllegalStateException("outbox unavailable")

        assertThatThrownBy { runBlocking { service.refresh(list.listType) } }
            .hasMessageContaining("outbox unavailable")
        coVerify(exactly = 0) { repo.markUpdated(any(), any()) }
    }

    private fun sampleList(
        id: UUID = UUID.randomUUID(),
        listType: String = "OFAC_SDN",
        enabled: Boolean = true,
        sourceUrl: String = "https://example.com/feed",
        lastEntryCount: Int? = null,
        cronHour: Int = 6,
        cronMinute: Int = 0,
        cronDays: String = "MON,TUE,WED,THU,FRI",
    ) = SanctionsList(
        id = id,
        listType = listType,
        displayName = listType,
        sourceUrl = sourceUrl,
        enabled = enabled,
        lastUpdatedAt = null,
        lastEntryCount = lastEntryCount,
        cronHour = cronHour,
        cronMinute = cronMinute,
        cronDays = cronDays,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )
}
