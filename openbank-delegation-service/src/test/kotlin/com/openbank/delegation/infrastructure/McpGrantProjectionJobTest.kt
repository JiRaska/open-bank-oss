// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.PreparedQuery
import io.vertx.mutiny.sqlclient.Query
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.RowIterator
import io.vertx.mutiny.sqlclient.RowSet
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Optional

class McpGrantProjectionJobTest {

    @Test
    fun `a failed second query does not replace the complete snapshot`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val metrics = mockk<DomainMetrics>()
        val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
        every { metrics.registerWorkflowLiveness("mcp-grant-projection", any()) } returns recorder
        val pool = mockk<Pool>()
        val active = mockk<PreparedQuery<RowSet<Row>>>()
        val reviews = mockk<Query<RowSet<Row>>>()
        every { pool.preparedQuery(any<String>()) } returns active
        every { pool.query(any<String>()) } returns reviews
        every { active.execute(any()) } returnsMany listOf(
            Uni.createFrom().item(rows(grantCount(2))),
            Uni.createFrom().item(rows(grantCount(9))),
        )
        val overdue = mockk<Row>()
        every { overdue.getLong(0) } returns 3L
        val failure = IllegalStateException("overdue review count unavailable")
        every { reviews.execute() } returnsMany listOf(
            Uni.createFrom().item(rows(overdue)),
            Uni.createFrom().failure(failure),
        )
        val scheduler = McpGrantProjectionJob(pool, registry, metrics, Optional.empty())
        val overdueGauge = registry.get("openbank.delegation.breakglass.review.overdue").gauge()
        val grantsGauge = registry.get("openbank.delegation.mcp.active.grants").tag("client", "unlisted").gauge()
        assertThat(overdueGauge.value()).isNaN()
        assertThat(grantsGauge.value()).isNaN()

        scheduler.refresh()
        assertThat(overdueGauge.value()).isEqualTo(3.0)
        assertThat(grantsGauge.value()).isEqualTo(2.0)

        // Mutiny's coroutine bridge may recover the stack trace by copying the exception.
        assertThat(runCatching { scheduler.refresh() }.exceptionOrNull())
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("overdue review count unavailable")

        assertThat(overdueGauge.value()).isEqualTo(3.0)
        assertThat(grantsGauge.value()).isEqualTo(2.0)
        verify(exactly = 1) { recorder.recordRun(succeeded = 1) }
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }

    private fun grantCount(grants: Long): Row = mockk {
        every { getString("client_label") } returns "unlisted"
        every { getLong("grants") } returns grants
        every { getLong("clients") } returns 1L
    }

    private fun rows(vararg values: Row): RowSet<Row> = mockk {
        every { iterator() } answers {
            val rows = values.iterator()
            mockk<RowIterator<Row>> {
                every { hasNext() } answers { rows.hasNext() }
                every { next() } answers { rows.next() }
            }
        }
    }
}
