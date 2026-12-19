// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.workflow

import com.openbank.factoring.application.port.out.FactoringWorkflowPort
import com.openbank.factoring.application.workflow.FactoringReceivableWorkflow
import com.openbank.libs.temporal.TemporalConfig
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.inject.Provider
import java.time.Duration

@ApplicationScoped
class TemporalFactoringWorkflowAdapter @Inject constructor(
    private val client: Provider<WorkflowClient>,
    private val config: TemporalConfig,
) : FactoringWorkflowPort {
    override fun stateEntered(receivableId: String, state: String) {
        signalWithStart(receivableId, "stateEntered", state)
    }

    override fun accountingRequested(receivableId: String, operationId: String) {
        signalWithStart(receivableId, "accountingRequested", operationId)
    }

    private fun signalWithStart(receivableId: String, signal: String, argument: String) {
        if (!config.enabled()) return
        WorkflowStub.fromTyped(stub(receivableId)).signalWithStart(
            signal,
            arrayOf(argument),
            arrayOf(receivableId),
        )
    }

    private fun stub(receivableId: String): FactoringReceivableWorkflow {
        val workflow = client.get().newWorkflowStub(
            FactoringReceivableWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setWorkflowId("factoring-receivable-$receivableId")
                .setTaskQueue(config.taskQueue())
                .setWorkflowExecutionTimeout(Duration.ofDays(WORKFLOW_DAYS))
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                .build(),
        )
        return workflow
    }

    private companion object {
        const val WORKFLOW_DAYS = 365L
    }
}
