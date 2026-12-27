// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.PaymentFailedNoticeRetryPort
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowOptions
import io.temporal.workflow.Functions
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.UUID

@ApplicationScoped
class TemporalPaymentFailedNoticeRetry(
    private val workflowClient: WorkflowClient,
    @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-domestic-payments")
    private val railQueue: String,
) : PaymentFailedNoticeRetryPort {
    private val log = Logger.getLogger(TemporalPaymentFailedNoticeRetry::class.java)

    override fun schedule(paymentId: UUID) {
        val workflow = workflowClient.newWorkflowStub(
            PaymentFailedNoticeWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(PaymentFailedNoticeRun.queue(railQueue))
                .setWorkflowId(PaymentFailedNoticeRun.workflowId(paymentId))
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                .build(),
        )
        try {
            WorkflowClient.start(Functions.Proc1 { id: UUID -> workflow.send(id) }, paymentId)
        } catch (_: WorkflowExecutionAlreadyStarted) {
            log.debugf("The failure notice of payment %s is already taken care of", paymentId)
        }
    }
}
