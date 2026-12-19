// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.workflow

import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.Worker
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@Timeout(120)
class FactoringReceivableWorkflowTest {
    private lateinit var env: TestWorkflowEnvironment
    private lateinit var worker: Worker
    private lateinit var activities: RecordingActivities

    @BeforeEach
    fun setUp() {
        env = TestWorkflowEnvironment.newInstance()
        worker = env.newWorker(TASK_QUEUE)
        worker.registerWorkflowImplementationTypes(FactoringReceivableWorkflowImpl::class.java)
        activities = RecordingActivities()
        worker.registerActivitiesImplementations(activities)
        env.start()
    }

    @AfterEach
    fun tearDown() = env.close()

    @Test
    fun `funding and collection signals execute in order and settle the receivable`() {
        val stub = startWorkflow()
        stub.stateEntered("VERIFIED")
        stub.stateEntered("APPROVED")
        stub.accountingRequested(FUNDING_OPERATION)

        env.sleep(Duration.ofSeconds(1))
        stub.accountingRequested(COLLECTION_OPERATION)
        env.sleep(Duration.ofSeconds(1))

        assertThat(activities.posts).containsExactly(FUNDING_OPERATION, COLLECTION_OPERATION)
        assertThat(activities.recordings).containsExactly(
            FUNDING_OPERATION to JOURNAL_ID,
            COLLECTION_OPERATION to JOURNAL_ID,
        )
        assertThat(stub.state()).isEqualTo("SETTLED")
    }

    @Test
    fun `a duplicate accounting signal cannot execute one operation twice`() {
        val stub = startWorkflow()
        stub.accountingRequested(FUNDING_OPERATION)
        stub.accountingRequested(FUNDING_OPERATION)
        stub.stateEntered("RECOURSED")
        env.sleep(Duration.ofSeconds(1))

        assertThat(activities.posts).containsExactly(FUNDING_OPERATION)
        assertThat(activities.recordings).containsExactly(FUNDING_OPERATION to JOURNAL_ID)
    }

    @Test
    fun `a transient activity failure is retried with the same durable operation`() {
        activities.transientFailures = 1
        val stub = startWorkflow()
        stub.accountingRequested(FUNDING_OPERATION)
        stub.stateEntered("RECOURSED")
        env.sleep(Duration.ofSeconds(3))

        assertThat(activities.posts).containsExactly(FUNDING_OPERATION, FUNDING_OPERATION)
        assertThat(activities.recordings).containsExactly(FUNDING_OPERATION to JOURNAL_ID)
        assertThat(activities.attempts.get()).isEqualTo(2)
    }

    @Test
    fun `accounting signalled after a terminal business state is not lost`() {
        val stub = startWorkflow()
        stub.stateEntered("SETTLED")
        env.sleep(Duration.ofSeconds(1))

        stub.accountingRequested(FUNDING_OPERATION)
        env.sleep(Duration.ofSeconds(1))

        assertThat(activities.posts).containsExactly(FUNDING_OPERATION)
        assertThat(activities.recordings).containsExactly(FUNDING_OPERATION to JOURNAL_ID)
        assertThat(stub.state()).isEqualTo("FUNDED")
    }

    @Test
    fun `a terminal state without accounting completes without external effects`() {
        val stub = startWorkflow()
        stub.stateEntered("RECOURSED")
        env.sleep(Duration.ofSeconds(1))

        assertThat(activities.posts).isEmpty()
        assertThat(activities.recordings).isEmpty()
        assertThat(stub.state()).isEqualTo("RECOURSED")
    }

    @Test
    fun `a run that received many signals ends with an empty inbox so a new one can start`() {
        val stub = startWorkflow()
        repeat(1_000) { stub.stateEntered("FUNDED") }
        env.sleep(Duration.ofSeconds(1))
        assertThat(isOpen(stub)).isTrue()

        stub.accountingRequested(COLLECTION_OPERATION)
        env.sleep(Duration.ofSeconds(1))

        assertThat(activities.recordings).containsExactly(COLLECTION_OPERATION to JOURNAL_ID)
        assertThat(isOpen(stub)).isFalse()
    }

    private fun isOpen(stub: FactoringReceivableWorkflow) = WorkflowStub.fromTyped(stub).describe().status ==
        WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING

    private fun startWorkflow(): FactoringReceivableWorkflow {
        val receivableId = UUID.randomUUID().toString()
        val stub = env.workflowClient.newWorkflowStub(
            FactoringReceivableWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(TASK_QUEUE)
                .setWorkflowExecutionTimeout(Duration.ofDays(1))
                .setWorkflowId("factoring-receivable-$receivableId")
                .build(),
        )
        WorkflowClient.start { stub.run(receivableId) }
        return stub
    }

    private class RecordingActivities : FactoringAccountingActivities {
        val posts = CopyOnWriteArrayList<String>()
        val recordings = CopyOnWriteArrayList<Pair<String, String>>()
        val attempts = AtomicInteger()
        var transientFailures = 0

        override fun postJournal(operationId: String): String {
            posts += operationId
            attempts.incrementAndGet()
            if (transientFailures > 0) {
                transientFailures--
                throw ApplicationFailure.newFailure("ledger unavailable", "LedgerUnavailable")
            }
            return JOURNAL_ID
        }

        override fun recordJournal(operationId: String, journalId: String): String {
            recordings += operationId to journalId
            return if (operationId == COLLECTION_OPERATION) "SETTLED" else "FUNDED"
        }
    }

    private companion object {
        const val TASK_QUEUE = "test-factoring-receivable"
        const val FUNDING_OPERATION = "funding-operation"
        const val COLLECTION_OPERATION = "collection-operation"
        const val JOURNAL_ID = "d0f3e550-84f2-4bb0-94ed-88c261dcf501"
    }
}
