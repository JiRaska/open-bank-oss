// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.temporal

import io.mockk.every
import io.mockk.mockk
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionMetadata
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import java.util.stream.Stream

class VisibilityJournalTest {
    @Test
    fun `retains execution lineage without business workflow ids`() {
        val row = mockk<WorkflowExecutionMetadata>()
        val run = UUID.randomUUID().toString()
        val parent = UUID.randomUUID().toString()
        val now = Instant.now()
        every { row.workflowType } returns "SweepWorkflow"
        every { row.execution } returns WorkflowExecution.newBuilder().setRunId(run).setWorkflowId("private").build()
        every { row.parentExecution } returns WorkflowExecution.newBuilder().setRunId(parent).build()
        every { row.status } returns WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        every { row.startTime } returns now
        every { row.closeTime } returns null
        assertThat(VisibilityJournal.record(row))
            .isEqualTo("OBRUN1 T - SweepWorkflow $run $parent RUNNING 0 ${now.toEpochMilli()} 0 0 END")
        every { row.taskQueue } returns "worker"
        val client = mockk<WorkflowClient>()
        every { client.listExecutions("filter") } answers { Stream.of(row) }
        val journal = VisibilityJournal()
        try {
            assertThat(journal.publish(client, "filter", "worker", now)).hasSize(1)
            assertThat(journal.publish(client, "filter", "other", now)).isEmpty()
        } finally {
            journal.close()
        }
        every { row.workflowType } returns "invalid type"
        assertThat(VisibilityJournal.record(row)).isNull()
    }
}
