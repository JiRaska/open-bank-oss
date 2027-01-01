// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.sepa.application.port.out.NoticeFailure
import com.openbank.sepa.domain.model.SepaPaymentStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class SepaCustomerNoticeWorkflowTest {
    private val env = TestWorkflowEnvironment.newInstance()
    private val paymentId = UUID.randomUUID()
    private val ownerReadable = AtomicBoolean(false)
    private val notices = mockk<SepaCustomerNoticeActivities> {
        every { notifyPaymentRejected(paymentId) } answers {
            check(ownerReadable.get()) { "synthetic outage" }
        }
    }
    private val failures = mutableListOf<NoticeFailure>()
    private val handOver = TemporalPaymentRejectedNotice(env.workflowClient, RAIL_QUEUE) { failures += it }

    @AfterEach
    fun close(): Unit = env.close()

    private fun startNoticeWorker() {
        val worker = env.newWorker(SepaCustomerNoticeRun.queue(RAIL_QUEUE))
        worker.registerWorkflowImplementationTypes(SepaCustomerNoticeWorkflowImpl::class.java)
        worker.registerActivitiesImplementations(notices)
        env.start()
    }

    private fun noticeRun(): WorkflowStub =
        env.workflowClient.newUntypedWorkflowStub(SepaCustomerNoticeRun.workflowId(paymentId))

    @Test
    fun `the notice outlasts an outage, and a second hand-over starts no other run`() {
        startNoticeWorker()

        handOver.schedule(paymentId)
        handOver.schedule(paymentId)
        env.sleep(Duration.ofHours(2))
        verify(atLeast = OUTAGE_ATTEMPTS) { notices.notifyPaymentRejected(paymentId) }

        ownerReadable.set(true)
        noticeRun().getResult(Void::class.java)
        handOver.schedule(paymentId)
        env.sleep(Duration.ofHours(1))

        val attempts = env.getWorkflowExecutionHistory(noticeRun().execution).events
            .count { it.hasActivityTaskCompletedEventAttributes() }
        assertThat(attempts).isEqualTo(1)
        assertThat(failures).isEmpty()
    }

    @Test
    fun `a hand-over that Temporal does not take is counted and reported`() {
        val unreachable = mockk<WorkflowClient> {
            every { newWorkflowStub(SepaCustomerNoticeWorkflow::class.java, any<WorkflowOptions>()) } throws
                IllegalStateException("no Temporal")
        }
        val failing = TemporalPaymentRejectedNotice(unreachable, RAIL_QUEUE) { failures += it }

        assertThatThrownBy { failing.schedule(paymentId) }.hasMessageContaining("no Temporal")
        assertThat(failures).containsExactly(NoticeFailure.NOT_SCHEDULED)
    }

    @Test
    fun `a notice that never finds its owner ends after its limit`() {
        startNoticeWorker()

        handOver.schedule(paymentId)

        noticeRun().getResult(Void::class.java)
        verify(atLeast = OUTAGE_ATTEMPTS) { notices.notifyPaymentRejected(paymentId) }
    }

    /** The rail's queue carries no notice: notices have a run and a queue of their own. */
    @Test
    fun `the payment ends while the notice waits, and its history names no notice`() {
        val rail = mockk<SepaPaymentActivities>(relaxed = true)
        every { rail.screenPayment(paymentId) } returns ScreeningDecision.CLEAR
        every { rail.submitToScheme(paymentId) } answers {
            handOver.schedule(paymentId)
            SepaPaymentStatus.REJECTED
        }
        val worker = env.newWorker(RAIL_QUEUE)
        worker.registerWorkflowImplementationTypes(SepaPaymentWorkflowImpl::class.java)
        worker.registerActivitiesImplementations(rail)
        startNoticeWorker()
        val payment = env.workflowClient.newWorkflowStub(
            SepaPaymentWorkflow::class.java,
            WorkflowOptions.newBuilder().setTaskQueue(RAIL_QUEUE).build(),
        )

        assertThat(payment.process(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)

        val history = env.getWorkflowExecutionHistory(WorkflowStub.fromTyped(payment).execution)
        assertThat(history.toJson(false)).doesNotContainIgnoringCase("notice").doesNotContain("MARKER")
        val notice = env.getWorkflowExecutionHistory(noticeRun().execution).events.first()
        assertThat(notice.workflowExecutionStartedEventAttributes.taskQueue.name)
            .isEqualTo("$RAIL_QUEUE-notices")
    }

    private companion object {
        const val RAIL_QUEUE = "test-sepa-payment"
        const val OUTAGE_ATTEMPTS = 20
    }
}
