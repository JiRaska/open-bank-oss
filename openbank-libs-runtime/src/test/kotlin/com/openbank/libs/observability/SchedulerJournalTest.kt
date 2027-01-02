// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.observability

import io.mockk.every
import io.mockk.mockk
import io.quarkus.scheduler.FailedExecution
import io.quarkus.scheduler.ScheduledExecution
import io.quarkus.scheduler.SkippedExecution
import io.quarkus.scheduler.StartedExecution
import io.quarkus.scheduler.SuccessfulExecution
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

class SchedulerJournalTest {
    @Test
    fun `matches terminal and skipped events without leaking trigger data`() {
        val now = Instant.now()
        val execution = mockk<ScheduledExecution>()
        every { execution.fireTime } returns now
        every { execution.scheduledFireTime } returns now
        every { execution.trigger.methodDescription } returns "demo.jobs.Sweep#run"
        every { execution.trigger.nextFireTime } returns now.plusSeconds(60)
        every { execution.trigger.id } returns "private-trigger"
        val events = listOf(
            StartedExecution(execution),
            FailedExecution(execution, IllegalStateException("private-error")),
            SuccessfulExecution(execution),
            SkippedExecution(execution, "private-reason"),
        )
        val records = events.map { requireNotNull(SchedulerRecord.format("demo", it, now)) }
        assertThat(records.map { it.split(" ")[4] }.distinct()).hasSize(1)
        assertThat(records.map { it.split(" ")[6] }).containsExactly("STARTED", "FAILED", "SUCCEEDED", "SKIPPED")
        records.forEach {
            assertThat(it).startsWith("OBRUN1 Q demo Sweep.run ").doesNotContain("private")
                .endsWith(" ${now.plusSeconds(60).toEpochMilli()} END")
        }
        assertThat(SchedulerRecord.format("demo", Any(), now)).isNull()
    }
}
