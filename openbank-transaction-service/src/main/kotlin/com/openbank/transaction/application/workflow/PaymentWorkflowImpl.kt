// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.domain.saga.SagaState
import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.common.VersioningBehavior
import io.temporal.failure.ActivityFailure
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowVersioningBehavior
import java.time.Duration
import java.util.UUID

/**
 * ADR-0120 Phase 1 payment workflow. Reproduces [PaymentSagaOrchestrator.executeSteps] /
 * `compensate` as a durable Temporal workflow: place the cover hold, post the ledger journal, and on
 * failure unwind whatever landed. A failed posting is not proof that nothing was posted, so the ledger is
 * asked before anything is unwound (see [ledgerHoldsJournal]).
 *
 * ActivityOptions/RetryOptions mirror `FxWorkflowImpl` (scheduleToClose 10 min, maxAttempts 3,
 * initialInterval 2 s, backoff 2.0).
 */
@Suppress("MagicNumber")
class PaymentWorkflowImpl(private val durableBranch: Boolean = false) : PaymentWorkflow {

    private val retryOptions: RetryOptions = RetryOptions.newBuilder()
        .setMaximumAttempts(MAX_ATTEMPTS)
        .setInitialInterval(Duration.ofSeconds(INITIAL_INTERVAL_SECONDS))
        .setBackoffCoefficient(BACKOFF_COEFFICIENT)
        .build()

    private val activityOptions: ActivityOptions = ActivityOptions.newBuilder()
        .setScheduleToCloseTimeout(Duration.ofMinutes(SCHEDULE_TO_CLOSE_MINUTES))
        .setRetryOptions(retryOptions)
        .build()

    /**
     * Options for the terminal write (#4238). Patient in SHAPE — retrying is strictly better than
     * giving up, because by the time this runs the money has already moved — but bounded like every
     * other activity in this workflow, and for a reason that is not about durability.
     *
     * `TransactionService` blocks the caller's HTTP request on `stub.execute()` inside
     * `Dispatchers.IO` until the workflow closes, so an activity's window is also a bound on a
     * pinned IO thread. The earlier 30-minute window with no attempt cap made a database failover
     * pin one thread per already-journalled payment for half an hour, which exhausts the dispatcher
     * and takes down endpoints that have nothing to do with payments. Ten minutes and
     * [MAX_ATTEMPTS] is what the four side-effecting activities already use, so the worst case
     * grows by one activity's window instead of by three.
     *
     * What this costs: an outage longer than ten minutes now fails the WORKFLOW rather than
     * converging. That is the same visible-in-Temporal outcome the 30-minute window ended in — it
     * simply arrives sooner, and a failed workflow next to a stale row is still far better than a
     * COMPLETED workflow next to a PENDING one, which is the defect #4238 fixed.
     */
    private val finalisationOptions: ActivityOptions = ActivityOptions.newBuilder()
        .setScheduleToCloseTimeout(Duration.ofMinutes(SCHEDULE_TO_CLOSE_MINUTES))
        .setRetryOptions(
            RetryOptions.newBuilder()
                .setMaximumAttempts(MAX_ATTEMPTS)
                .setInitialInterval(Duration.ofSeconds(INITIAL_INTERVAL_SECONDS))
                .setBackoffCoefficient(BACKOFF_COEFFICIENT)
                .setMaximumInterval(Duration.ofSeconds(FINALISATION_MAX_INTERVAL_SECONDS))
                .build(),
        )
        .build()

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val INITIAL_INTERVAL_SECONDS = 2L
        private const val BACKOFF_COEFFICIENT = 2.0
        private const val SCHEDULE_TO_CLOSE_MINUTES = 10L
        private const val FINALISATION_MAX_INTERVAL_SECONDS = 30L

        /** Histories recorded before this change compensate without asking the ledger. */
        private const val ASK_LEDGER_CHANGE_ID = "ask-ledger-before-compensation"
        private const val ASK_LEDGER_VERSION = 1

        /**
         * How long an empty answer is left to stand before it is asked again. The posting call gives up
         * after 2 s, but the ledger keeps working on the request it received and can still commit it.
         */
        private const val IN_FLIGHT_POSTING_SECONDS = 30L
    }

    private val durableOptions = ActivityOptions.newBuilder()
        .setStartToCloseTimeout(Duration.ofSeconds(FINALISATION_MAX_INTERVAL_SECONDS))
        .setRetryOptions(
            RetryOptions.newBuilder().setMaximumAttempts(0)
                .setInitialInterval(Duration.ofSeconds(INITIAL_INTERVAL_SECONDS))
                .setMaximumInterval(Duration.ofSeconds(FINALISATION_MAX_INTERVAL_SECONDS)).build(),
        )
        .build()

    private val durable: PaymentActivities = Workflow.newActivityStub(PaymentActivities::class.java, durableOptions)

    private val activities: PaymentActivities =
        Workflow.newActivityStub(PaymentActivities::class.java, activityOptions)

    private val finalisation: PaymentActivities =
        Workflow.newActivityStub(PaymentActivities::class.java, finalisationOptions)

    @WorkflowVersioningBehavior(VersioningBehavior.PINNED)
    override fun execute(transactionId: UUID): SagaState {
        var holdId: UUID = PaymentActivities.SENTINEL_HOLD
        var postingAttempted = false

        // placeHold is inside the try so an exhausted-retry hold failure also lands in compensation and
        // returns COMPENSATED (matching PaymentSagaOrchestrator.executeSteps, whose whole body is the
        // try) rather than failing the workflow and orphaning the transaction. holdId is still the
        // sentinel in that case, so the catch releases nothing.
        val state = try {
            holdId = if (durableBranch) durable.placeHold(transactionId) else activities.placeHold(transactionId)
            postingAttempted = true
            if (durableBranch) durable.postJournal(transactionId) else activities.postJournal(transactionId)

            // No direct balance debit/credit and no success-path hold release: the ledger projection in
            // balance-service is the sole booked-mover and releases the cover hold as the booked delta
            // lands. Releasing the hold here would reopen the overspend window the projection closes.
            SagaState.COMPLETED
        } catch (ex: ActivityFailure) {
            val log = Workflow.getLogger(PaymentWorkflowImpl::class.java)
            if (postingAttempted && ledgerHoldsJournal(transactionId)) {
                // The money moved, so the payment is complete. It is not reversed: the ledger is the
                // golden source (ADR-0039), the customer asked for this payment, and only the answer
                // was lost. The hold stays for the projection, exactly as on the ordinary path.
                log.warn("Payment workflow $transactionId lost the ledger answer; the journal is posted", ex)
                SagaState.COMPLETED
            } else {
                log.warn("Payment workflow $transactionId failed; running compensation", ex)
                // Nothing stands in the ledger, so the hold is all there is to unwind. Best-effort: it has a TTL,
                // so a failed release still records COMPENSATED.
                if (holdId != PaymentActivities.SENTINEL_HOLD) {
                    activities.releaseHold(holdId)
                }
                SagaState.COMPENSATED
            }
        }

        // The terminal write is the LAST STEP OF THIS WORKFLOW, not caller code after execute()
        // returns (#4238). Before, TransactionService wrote the status once the blocking
        // stub.execute() came back, so the durable half of a payment ended at the journal posting
        // and the record of it lived in one HTTP request: a pod eviction in that window left the
        // money moved, the workflow COMPLETED, and the row PENDING forever with no completed event.
        // Outside the try/catch on purpose — a finalisation failure must NOT drop into compensation
        // and reverse a journal that already settled; it fails the workflow instead, and Temporal
        // retries the activity from history.
        if (state == SagaState.COMPLETED) {
            if (durableBranch) durable.markCompleted(transactionId) else finalisation.markCompleted(transactionId)
        } else {
            val writer = if (durableBranch) durable else finalisation
            writer.markFailed(transactionId, "Payment workflow did not complete (state=$state)")
        }
        return state
    }

    /**
     * Whether the ledger holds a standing journal for a payment whose posting failed.
     *
     * The question is retried without a limit: while the ledger cannot be asked, the payment stays open
     * (PENDING, visible to the stuck-payment alert) and is neither failed nor unwound on a guess. An
     * empty answer counts only when it is repeated after [IN_FLIGHT_POSTING_SECONDS].
     */
    private fun ledgerHoldsJournal(transactionId: UUID): Boolean {
        val version = Workflow.getVersion(ASK_LEDGER_CHANGE_ID, Workflow.DEFAULT_VERSION, ASK_LEDGER_VERSION)
        if (version == Workflow.DEFAULT_VERSION) return false
        var state = durable.ledgerJournalState(transactionId)
        if (state == LedgerJournalState.ABSENT) {
            Workflow.sleep(Duration.ofSeconds(IN_FLIGHT_POSTING_SECONDS))
            state = durable.ledgerJournalState(transactionId)
        }
        return state == LedgerJournalState.POSTED
    }
}
