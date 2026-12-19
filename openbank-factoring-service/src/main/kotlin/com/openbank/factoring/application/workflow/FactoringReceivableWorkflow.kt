// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.workflow

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.time.Duration
import java.util.ArrayDeque

/** Durable orchestration only: PostgreSQL remains the authority for business state and commands. */
@WorkflowInterface
interface FactoringReceivableWorkflow {
    @WorkflowMethod
    fun run(receivableId: String)

    @SignalMethod
    fun stateEntered(state: String)

    @SignalMethod
    fun accountingRequested(operationId: String)

    @QueryMethod
    fun state(): String
}

@ActivityInterface
interface FactoringAccountingActivities {
    fun postJournal(operationId: String): String
    fun recordJournal(operationId: String, journalId: String): String
}

class FactoringReceivableWorkflowImpl : FactoringReceivableWorkflow {
    private val activities = Workflow.newActivityStub(
        FactoringAccountingActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(ACTIVITY_TIMEOUT_SECONDS))
            .setRetryOptions(
                RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofSeconds(RETRY_INITIAL_SECONDS))
                    .setMaximumInterval(Duration.ofSeconds(RETRY_MAX_SECONDS))
                    .setBackoffCoefficient(RETRY_BACKOFF)
                    .setMaximumAttempts(0)
                    .setDoNotRetry("FactoringAccountingRefused")
                    .build(),
            )
            .build(),
    )
    private val pending = ArrayDeque<String>()
    private val knownOperations = mutableSetOf<String>()
    private var signals = 0
    private var currentState = "SUBMITTED"

    override fun run(receivableId: String) {
        while (true) {
            // Business terminality must not close the inbox for a late accounting recovery signal.
            Workflow.await { pending.isNotEmpty() }
            while (pending.isNotEmpty()) {
                val journalId = activities.postJournal(pending.first)
                currentState = activities.recordJournal(pending.removeFirst(), journalId)
            }
            // The server accepts a limited number of signals per run. The inbox is empty and PostgreSQL
            // holds every operation, so this run can end: signal-with-start opens the next one.
            // The inbox is read last: asking for the version can let a waiting signal in.
            if (signals >= SIGNALS_PER_RUN && endsLongRuns() && pending.isEmpty()) return
        }
    }

    /** Runs started before this rule replay without it. */
    private fun endsLongRuns() =
        Workflow.getVersion("end-long-run", Workflow.DEFAULT_VERSION, 1) != Workflow.DEFAULT_VERSION

    override fun stateEntered(state: String) {
        signals++
        currentState = state
    }

    override fun accountingRequested(operationId: String) {
        signals++
        if (knownOperations.add(operationId)) pending.addLast(operationId)
    }

    override fun state(): String = currentState

    private companion object {
        const val ACTIVITY_TIMEOUT_SECONDS = 30L
        const val RETRY_INITIAL_SECONDS = 1L
        const val RETRY_MAX_SECONDS = 30L
        const val RETRY_BACKOFF = 2.0

        // Well below the 10,000 signals a Temporal server accepts per run by default.
        const val SIGNALS_PER_RUN = 1_000
    }
}
