// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import io.temporal.api.common.v1.Payloads
import io.temporal.api.failure.v1.Failure
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.common.converter.DataConverter
import java.util.Optional

/**
 * Where a payment's run failed, reduced to what decides how the payment has to end. [label] is its metric tag.
 * A decision that was already taken must survive the failure of the step that should have written it.
 */
sealed interface FailedStep {
    val label: String

    /** No control objected: screening was clear, and the fraud check passed or was never started. */
    data object NoObjection : FailedStep {
        override val label = "technical"
    }

    /** The fraud gate had decided to reject for [cause]; only the write is missing. */
    data class FraudRejection(val cause: FraudRejectCause) : FailedStep {
        override val label = "fraud"
    }

    /** Screening had decided to reject; only the write is missing. */
    data object SanctionsRejection : FailedStep {
        override val label = "sanctions"
    }

    /**
     * It is not known whether a control objected. The fraud check itself is here: an attempt may have decided,
     * and opened a review case, without its answer reaching the run.
     */
    data class Unclear(val activity: String?) : FailedStep {
        override val label = "unclear"
    }

    companion object {
        private const val REJECT_FOR_FRAUD = "RejectForFraud"
        val LABELS = listOf("technical", "fraud", "sanctions", "unclear")

        /** Reads the step from the [history] of a run that FAILED. Throws if a fraud rejection carries no cause. */
        fun of(history: List<HistoryEvent>, converter: DataConverter): FailedStep {
            val failure = history.lastOrNull { it.hasWorkflowExecutionFailedEventAttributes() }
                ?.workflowExecutionFailedEventAttributes?.failure
            val activity = failure?.failedActivity()
            return when (activity) {
                "ValidatePayment", "SubmitScheme" -> NoObjection
                REJECT_FOR_FRAUD -> FraudRejection(history.inputOf(REJECT_FOR_FRAUD).fraudCause(converter))
                "RejectPayment" -> SanctionsRejection
                else -> Unclear(activity)
            }
        }

        private fun Failure.failedActivity(): String? = generateSequence(this) { if (it.hasCause()) it.cause else null }
            .firstOrNull { it.hasActivityFailureInfo() }
            ?.activityFailureInfo?.activityType?.name

        private fun List<HistoryEvent>.inputOf(activity: String): Payloads = last {
            it.hasActivityTaskScheduledEventAttributes() &&
                it.activityTaskScheduledEventAttributes.activityType.name == activity
        }.activityTaskScheduledEventAttributes.input

        private fun Payloads.fraudCause(converter: DataConverter): FraudRejectCause = checkNotNull(
            converter.fromPayloads(
                1,
                Optional.of(this),
                FraudRejectCause::class.java,
                FraudRejectCause::class.java,
            ),
        ) { "The scheduled fraud rejection carries no cause" }
    }
}
