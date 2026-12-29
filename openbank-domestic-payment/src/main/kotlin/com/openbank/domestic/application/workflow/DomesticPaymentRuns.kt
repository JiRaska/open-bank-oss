// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import java.util.UUID

/**
 * The one place a workflow run of a domestic payment is started or woken, and so the one place the
 * task queue of a run is chosen ([AdmissionRun]): the first run of a payment, a re-drive of a
 * RECEIVED one, the recovery of a HELD one, and the nudge that tells a run its hold changed.
 *
 * Every call here blocks on Temporal: call it off the event loop.
 */
class DomesticPaymentRuns(private val workflowClient: WorkflowClient, private val railQueue: String) {

    /** The first run of a new payment. [chainOn] is the rail's admission switch as the caller read it. */
    fun start(paymentId: UUID, chainOn: Boolean) {
        WorkflowClient.start(stub(paymentId, chainOn, reuse = false)::process, paymentId)
    }

    /**
     * Another run for a payment still RECEIVED, unless one is open. True when a run was started.
     *
     * The SAME workflow id as the first run, with the reuse policy stated rather than inherited: a
     * new run may start only once the previous one has closed. A hold decision is addressed to
     * this id and so always reaches the current run.
     */
    fun redrive(paymentId: UUID, chainOn: Boolean): Boolean = startUnlessOpen(paymentId, chainOn)

    /**
     * A run for a payment that is HELD and has none. True when a run was started. Always an
     * admission run, whatever the switch says: turning the chain off must not strand its holds.
     */
    fun recoverHeld(paymentId: UUID): Boolean = startUnlessOpen(paymentId, chainOn = true)

    /** Tell the payment's open run that its hold changed. False when no run is open. */
    fun nudgeHold(paymentId: UUID): Boolean = try {
        workflowClient
            .newWorkflowStub(DomesticPaymentWorkflow::class.java, domesticPaymentWorkflowId(paymentId))
            .holdChanged()
        true
    } catch (_: WorkflowNotFoundException) {
        false
    }

    /**
     * The step at which the payment's latest run FAILED. Null for an open run, for any other end, and when
     * Temporal does not know a run. Throws when Temporal cannot be asked.
     */
    fun failedStep(paymentId: UUID): FailedStep? {
        val run = try {
            workflowClient.workflowServiceStubs.blockingStub().describeWorkflowExecution(
                DescribeWorkflowExecutionRequest.newBuilder()
                    .setNamespace(workflowClient.options.namespace)
                    .setExecution(WorkflowExecution.newBuilder().setWorkflowId(domesticPaymentWorkflowId(paymentId)))
                    .build(),
            ).workflowExecutionInfo
        } catch (ex: StatusRuntimeException) {
            if (ex.status.code != Status.Code.NOT_FOUND) throw ex
            return null
        }
        if (run.status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED) return null
        val history = workflowClient.fetchHistory(run.execution.workflowId, run.execution.runId)
        return FailedStep.of(history.events, workflowClient.options.dataConverter)
    }

    private fun startUnlessOpen(paymentId: UUID, chainOn: Boolean): Boolean = try {
        WorkflowClient.start(stub(paymentId, chainOn, reuse = true)::process, paymentId)
        true
    } catch (_: WorkflowExecutionAlreadyStarted) {
        false
    }

    private fun stub(paymentId: UUID, chainOn: Boolean, reuse: Boolean): DomesticPaymentWorkflow {
        val options = WorkflowOptions.newBuilder()
            .setTaskQueue(if (chainOn) AdmissionRun.queue(railQueue) else railQueue)
            .setWorkflowId(domesticPaymentWorkflowId(paymentId))
        if (reuse) {
            options
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
        }
        return workflowClient.newWorkflowStub(DomesticPaymentWorkflow::class.java, options.build())
    }
}
