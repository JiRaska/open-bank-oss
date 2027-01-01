// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.domain.saga.SagaState
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.workflow.Workflow
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

/** The real client against a running workflow: the type name, the time limit and the failure all matter. */
class PaymentOutcomeWaitTest {
    private lateinit var env: TestWorkflowEnvironment

    @BeforeEach
    fun setUp() {
        env = TestWorkflowEnvironment.newInstance()
        env.newWorker(TASK_QUEUE).registerWorkflowImplementationTypes(ScriptedPaymentWorkflow::class.java)
        env.start()
    }

    @AfterEach
    fun tearDown() = env.close()

    @Test
    fun `a finished payment answers with its outcome`(): Unit = runBlocking {
        assertThat(start(FINISHES).outcomeWithin(LONG)).isEqualTo(SagaState.COMPLETED)
    }

    @Test
    fun `an open payment stops the wait, not the workflow`(): Unit = runBlocking {
        val stub = start(STAYS_OPEN)

        assertThat(stub.outcomeWithin(SHORT)).isNull()

        assertThat(stub.describe().status.name).endsWith("RUNNING")
    }

    @Test
    fun `a failed workflow is an error and not an open payment`(): Unit = runBlocking {
        val failure = runCatching { start(FAILS).outcomeWithin(LONG) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(WorkflowFailedException::class.java)
    }

    private fun start(id: UUID): WorkflowStub = env.workflowClient.newUntypedWorkflowStub(
        PaymentWorkflow::class.java.simpleName,
        WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("payment-$id").build(),
    ).also { it.start(id) }

    class ScriptedPaymentWorkflow : PaymentWorkflow {
        override fun execute(transactionId: UUID): SagaState {
            if (transactionId == STAYS_OPEN) Workflow.await { false }
            if (transactionId == FAILS) throw ApplicationFailure.newNonRetryableFailure("synthetic", "Synthetic")
            return SagaState.COMPLETED
        }
    }

    private companion object {
        const val TASK_QUEUE = "payment-outcome-wait"
        val SHORT: Duration = Duration.ofSeconds(1)
        val LONG: Duration = Duration.ofSeconds(30)
        val FINISHES: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val STAYS_OPEN: UUID = UUID.fromString("00000000-0000-4000-8000-000000000002")
        val FAILS: UUID = UUID.fromString("00000000-0000-4000-8000-000000000003")
    }
}
