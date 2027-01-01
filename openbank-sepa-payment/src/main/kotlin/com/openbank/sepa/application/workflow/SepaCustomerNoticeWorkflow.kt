// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.time.Duration
import java.util.UUID

/** Runs of [SepaCustomerNoticeWorkflow] have a queue of their own, so only a build that knows them polls it. */
object SepaCustomerNoticeRun {
    fun queue(railQueue: String): String = "$railQueue-notices"

    fun workflowId(paymentId: UUID): String = "sepa-failed-notice-$paymentId"
}

/**
 * Tells the owner of the debtor account that a payment was rejected at submission, however long the owner
 * cannot be read. It is a run of its own, so the payment's workflow and its recorded histories stay as they
 * are, and a payment's end never waits for a notice.
 */
@WorkflowInterface
interface SepaCustomerNoticeWorkflow {
    @WorkflowMethod
    fun send(paymentId: UUID)
}

class SepaCustomerNoticeWorkflowImpl : SepaCustomerNoticeWorkflow {
    private val activities = Workflow.newActivityStub(
        SepaCustomerNoticeActivities::class.java,
        ActivityOptions.newBuilder()
            .setScheduleToCloseTimeout(GIVE_UP_AFTER)
            .setStartToCloseTimeout(ONE_ATTEMPT)
            .setRetryOptions(
                RetryOptions.newBuilder()
                    .setInitialInterval(FIRST_INTERVAL)
                    .setMaximumInterval(LONGEST_INTERVAL)
                    .build(),
            )
            .build(),
    )

    override fun send(paymentId: UUID) {
        try {
            activities.notifyPaymentRejected(paymentId)
        } catch (gaveUp: ActivityFailure) {
            Workflow.getLogger(SepaCustomerNoticeWorkflowImpl::class.java)
                .error("The owner of rejected payment $paymentId was not told: no recipient in time", gaveUp)
        }
    }

    private companion object {
        // The same terms as the domestic rail's notice run.
        val GIVE_UP_AFTER: Duration = Duration.ofDays(7)
        val ONE_ATTEMPT: Duration = Duration.ofMinutes(1)
        val FIRST_INTERVAL: Duration = Duration.ofSeconds(2)
        val LONGEST_INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
