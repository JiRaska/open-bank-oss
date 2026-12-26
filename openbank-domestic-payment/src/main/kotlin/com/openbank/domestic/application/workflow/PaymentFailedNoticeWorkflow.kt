// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.CanceledFailure
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.time.Duration
import java.util.UUID

/** Runs of [PaymentFailedNoticeWorkflow] have a queue of their own, so only a build that knows them polls it. */
object PaymentFailedNoticeRun {
    fun queue(railQueue: String): String = "$railQueue-notices"

    fun workflowId(paymentId: UUID): String = "domestic-failed-notice-$paymentId"
}

/**
 * Tells the account owner that a payment failed when the owner could not be resolved at the time of the
 * rejection, typically because account-service was down. It is a run of its own, so the payment's workflow and
 * its recorded histories stay as they are, also for a worker of the previous version, and a payment's end never
 * waits for a notice.
 */
@WorkflowInterface
interface PaymentFailedNoticeWorkflow {
    @WorkflowMethod
    fun send(paymentId: UUID)
}

@ActivityInterface
interface PaymentFailedNoticeActivities {
    /** Fails, and so is retried, while the owner cannot be resolved. Ends quietly if the account does not exist. */
    @ActivityMethod
    fun sendPaymentFailedNotice(paymentId: UUID)

    /** Counts a notice that was given up, for the alert. */
    @ActivityMethod
    fun recordNoticeGivenUp(paymentId: UUID)
}

class PaymentFailedNoticeWorkflowImpl : PaymentFailedNoticeWorkflow {
    private val activities = Workflow.newActivityStub(
        PaymentFailedNoticeActivities::class.java,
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
            activities.sendPaymentFailedNotice(paymentId)
        } catch (gaveUp: ActivityFailure) {
            if (gaveUp.cause is CanceledFailure) throw gaveUp
            activities.recordNoticeGivenUp(paymentId)
        }
    }

    private companion object {
        // The same terms as the SEPA rail's notice step.
        val GIVE_UP_AFTER: Duration = Duration.ofDays(7)
        val ONE_ATTEMPT: Duration = Duration.ofMinutes(1)
        val FIRST_INTERVAL: Duration = Duration.ofSeconds(2)
        val LONGEST_INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
