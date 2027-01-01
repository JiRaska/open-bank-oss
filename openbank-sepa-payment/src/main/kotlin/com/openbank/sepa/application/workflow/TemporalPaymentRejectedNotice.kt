// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.sepa.application.port.out.NoticeFailure
import com.openbank.sepa.application.port.out.PaymentRejectedNoticePort
import com.openbank.sepa.application.port.out.RejectedNoticeMetricsPort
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
class TemporalPaymentRejectedNotice(
    private val workflowClient: WorkflowClient,
    @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-sepa-payment")
    private val railQueue: String,
    private val metrics: RejectedNoticeMetricsPort,
) : PaymentRejectedNoticePort {
    private val log = Logger.getLogger(TemporalPaymentRejectedNotice::class.java)

    @Suppress("TooGenericExceptionCaught")
    override fun schedule(paymentId: UUID) {
        try {
            val workflow = workflowClient.newWorkflowStub(
                SepaCustomerNoticeWorkflow::class.java,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(SepaCustomerNoticeRun.queue(railQueue))
                    .setWorkflowId(SepaCustomerNoticeRun.workflowId(paymentId))
                    .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                    .build(),
            )
            WorkflowClient.start(Functions.Proc1 { id: UUID -> workflow.send(id) }, paymentId)
        } catch (_: WorkflowExecutionAlreadyStarted) {
            log.debugf("The rejection notice of payment %s is already taken care of", paymentId)
        } catch (ex: Exception) {
            metrics.failed(NoticeFailure.NOT_SCHEDULED)
            throw ex
        }
    }
}
