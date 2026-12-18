// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.application.usecase

import com.openbank.tax.application.port.out.StatutoryReturnHistoryRepository
import com.openbank.tax.domain.returns.Periodicity
import com.openbank.tax.domain.returns.ReportingPeriod
import com.openbank.tax.domain.returns.ReturnHistoryCursor
import com.openbank.tax.domain.returns.ReturnHistoryFilter
import com.openbank.tax.domain.returns.ReturnStatus
import com.openbank.tax.domain.returns.StatutoryReturn
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class StatutoryReturnHistoryServiceTest {
    private val july = ReportingPeriod(Periodicity.MONTH, LocalDate.of(2026, 7, 31))
    private val t0 = Instant.parse("2026-08-05T09:00:00Z")

    private fun row(n: Int, at: Instant, revision: Int = 1, status: ReturnStatus = ReturnStatus.ASSEMBLED) =
        StatutoryReturn(
            id = UUID.fromString("00000000-0000-0000-0000-%012d".format(n)),
            catalogueId = "cat",
            catalogueVersion = 1,
            returnCode = "R",
            entityId = "company",
            period = july,
            revision = revision,
            status = status,
            datapoints = emptyMap(),
            contentHash = "h$n",
            dueDate = july.endDate.plusDays(20),
            assembledBy = "maker",
            assembledAt = at,
        )

    /** Keyset semantics exactly as the SQL: (assembledAt, id) descending, strictly after the cursor. */
    private class FakeHistory(val rows: List<StatutoryReturn>) : StatutoryReturnHistoryRepository {
        override suspend fun history(filter: ReturnHistoryFilter, after: ReturnHistoryCursor?, limit: Int) = rows
            .filter { filter.statuses.isEmpty() || it.status in filter.statuses }
            .sortedWith(compareByDescending<StatutoryReturn> { it.assembledAt }.thenByDescending { it.id })
            .filter { r ->
                after == null ||
                    r.assembledAt < after.assembledAt ||
                    (r.assembledAt == after.assembledAt && r.id < after.id)
            }
            .take(limit)

        override suspend fun allHeaders() = rows

        override suspend fun revisions(
            catalogueId: String,
            returnCode: String,
            entityId: String,
            period: ReportingPeriod,
        ) = rows.filter { it.returnCode == returnCode && it.period == period }.sortedBy { it.revision }
    }

    // Three share one instant: the id tiebreak is what keeps paging gap- and repeat-free.
    private val rows =
        listOf(row(1, t0), row(2, t0), row(3, t0), row(4, t0.plusSeconds(60)), row(5, t0.minusSeconds(60)))
    private val lifecycle = mockk<StatutoryReturnService>()
    private val service = StatutoryReturnHistoryService(FakeHistory(rows), lifecycle)

    @Test
    fun `paging one row at a time visits every revision once, newest first, then stops`(): Unit = runBlocking {
        val seen = mutableListOf<UUID>()
        var cursor: ReturnHistoryCursor? = null
        var pages = 0
        do {
            val page = service.page(ReturnHistoryFilter(), cursor, limit = 1)
            seen += page.returns.map { it.id }
            cursor = page.next
            pages++
        } while (cursor != null)
        assertThat(pages).isEqualTo(rows.size)
        assertThat(seen).containsExactly(rows[3].id, rows[2].id, rows[1].id, rows[0].id, rows[4].id)
    }

    @Test
    fun `a page that holds everything reports no next page`(): Unit = runBlocking {
        val page = service.page(ReturnHistoryFilter(), null, limit = rows.size)
        assertThat(page.returns).hasSize(rows.size)
        assertThat(page.next).isNull()
    }

    @Test
    fun `the correction chain of a revision lists every revision of its return and period`(): Unit = runBlocking {
        val r1 = row(10, t0, revision = 1, status = ReturnStatus.REJECTED)
        val r2 = row(11, t0.plusSeconds(1), revision = 2)
        val svc = StatutoryReturnHistoryService(FakeHistory(listOf(r2, r1)), lifecycle)
        coEvery { lifecycle.get(r2.id) } returns r2
        assertThat(svc.revisionsOf(r2.id).map { it.revision }).containsExactly(1, 2)
    }

    @Test
    fun `a page size outside the bound is refused, not an unbounded scan`(): Unit = runBlocking {
        assertThatThrownBy { runBlocking { service.page(ReturnHistoryFilter(), null, 0) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { runBlocking { service.page(ReturnHistoryFilter(), null, 201) } }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    /**
     * The deprecated unpaged list used to go through the lifecycle repository, which loads every
     * line of every revision (one query per revision) only for the response to drop them. It must
     * now be a single header-only read and never touch the lifecycle side at all.
     */
    @Test
    fun `the unpaged list reads headers once and never loads lines through the lifecycle`(): Unit = runBlocking {
        val headers = mockk<StatutoryReturnHistoryRepository>()
        val strictLifecycle = mockk<StatutoryReturnService>()
        coEvery { headers.allHeaders() } returns rows

        val listed = StatutoryReturnHistoryService(headers, strictLifecycle).all()

        assertThat(listed).isEqualTo(rows)
        assertThat(listed).allSatisfy { assertThat(it.lines).isEmpty() }
        coVerify(exactly = 1) { headers.allHeaders() }
        confirmVerified(headers, strictLifecycle)
    }
}
