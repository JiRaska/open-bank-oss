// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.infrastructure.temporal

import com.openbank.campaign.application.port.out.JourneyType
import com.openbank.campaign.application.workflow.CampaignJourneyWorkflow
import io.mockk.every
import io.mockk.mockk
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class TemporalJourneySignallerIoTest {
    @Test
    fun `startJourney runs the blocking Temporal call off the caller thread`(): Unit = runBlocking {
        val caller = Thread.currentThread()
        val observed = AtomicReference<Thread>()
        val client = mockk<WorkflowClient>()
        every {
            client.newWorkflowStub(CampaignJourneyWorkflow::class.java, any<WorkflowOptions>())
        } answers {
            observed.set(Thread.currentThread())
            error("recorded the Temporal thread")
        }

        val signaller = TemporalJourneySignaller(client, "openbank-campaign", "openbank-campaign-decision")
        val failure = runCatching {
            signaller.startJourney(UUID.randomUUID(), UUID.randomUUID(), JourneyType.LINEAR)
        }.exceptionOrNull()

        assertThat(failure).hasMessage("recorded the Temporal thread")
        assertThat(observed.get()).isNotNull
        assertThat(observed.get()).isNotSameAs(caller)
    }

    @Test
    fun `a journey signal runs the blocking Temporal call off the caller thread`(): Unit = runBlocking {
        val caller = Thread.currentThread()
        val observed = AtomicReference<Thread>()
        val client = mockk<WorkflowClient>()
        every {
            client.newWorkflowStub(CampaignJourneyWorkflow::class.java, any<String>())
        } answers {
            observed.set(Thread.currentThread())
            error("recorded the Temporal thread")
        }

        val signaller = TemporalJourneySignaller(client, "openbank-campaign", "openbank-campaign-decision")
        val failure = runCatching {
            signaller.signalGoalReached(UUID.randomUUID(), UUID.randomUUID())
        }.exceptionOrNull()

        assertThat(failure).hasMessage("recorded the Temporal thread")
        assertThat(observed.get()).isNotNull
        assertThat(observed.get()).isNotSameAs(caller)
    }
}
