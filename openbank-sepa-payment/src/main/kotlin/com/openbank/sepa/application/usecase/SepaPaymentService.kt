// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.usecase

import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.fincrime.admission.PaymentLimitSettlement
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.iso20022.Pacs004Reader
import com.openbank.libs.observability.DomainMetrics
import com.openbank.sepa.application.port.`in`.CreateSepaPaymentCommand
import com.openbank.sepa.application.port.`in`.HandlePaymentReturnCommand
import com.openbank.sepa.application.port.`in`.ListSepaPaymentsQuery
import com.openbank.sepa.application.port.`in`.SepaPaymentUseCase
import com.openbank.sepa.application.port.`in`.TransitionSepaPaymentStatusCommand
import com.openbank.sepa.application.port.out.PaymentLimitPort
import com.openbank.sepa.application.port.out.ReversalOutcome
import com.openbank.sepa.application.port.out.ReversalPort
import com.openbank.sepa.application.port.out.ReversalUnavailableException
import com.openbank.sepa.application.port.out.SepaPaymentEventPublisher
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.workflow.SepaPaymentWorkflow
import com.openbank.sepa.domain.event.RETURN_EVIDENCE_EVENT_TYPE
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaRejectReason
import com.openbank.sepa.domain.model.SepaReturnIntent
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

// #10911/#11059 phase 3 (money-path): extends the libs-domain base so libs-runtime's
// ResourceNotFoundExceptionMapper handles the 404 (default code "NOT_FOUND", matching the
// deleted local SepaPaymentNotFoundMapper's ErrorCode.NOT_FOUND.code byte for byte). See
// SepaPaymentExceptionMapperEquivalenceTest.
class SepaPaymentNotFoundException(paymentId: UUID) : ResourceNotFoundException("SEPA payment not found: $paymentId")

// Same as above, mapped 409 by ResourceConflictExceptionMapper (default code "CONFLICT",
// matching the deleted local InvalidSepaPaymentStateTransitionMapper byte for byte).
class InvalidSepaPaymentStateTransitionException(message: String) : ResourceConflictException(message)

@Suppress("TooManyFunctions", "LongParameterList", "UnusedPrivateMember")
@ApplicationScoped
class SepaPaymentService(
    private val paymentRepository: SepaPaymentRepository,
    private val eventPublisher: SepaPaymentEventPublisher,
    private val reversalPort: ReversalPort,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-sepa-payment")
    private val temporalTaskQueue: String,
    private val workflowClient: WorkflowClient,
    private val clock: Clock,
    private val paymentLimits: PaymentLimitPort = PaymentLimitPort.Disabled,
) : SepaPaymentUseCase {

    @Inject
    constructor(
        paymentRepository: SepaPaymentRepository,
        eventPublisher: SepaPaymentEventPublisher,
        reversalPort: ReversalPort,
        metrics: DomainMetrics,
        @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-sepa-payment")
        temporalTaskQueue: String,
        workflowClient: WorkflowClient,
        paymentLimits: PaymentLimitPort,
    ) : this(
        paymentRepository,
        eventPublisher,
        reversalPort,
        metrics,
        temporalTaskQueue,
        workflowClient,
        Clock.systemUTC(),
        paymentLimits,
    )

    private val log = Logger.getLogger(SepaPaymentService::class.java)

    companion object {
        private const val PAYMENT_CREATED_EVENT = "sepa.payment.created"
        private const val PAYMENT_STATUS_CHANGED_EVENT = "sepa.payment.status-changed"

        private const val ALERT_SANCTIONS_HIT = "SANCTIONS_HIT"
        private const val ALERT_AML_HOLD = "AML_HOLD"
        private const val ALERT_SCREENING_UNAVAILABLE = "SCREENING_UNAVAILABLE"
    }

    override suspend fun createPayment(command: CreateSepaPaymentCommand): SepaPayment {
        // #10916: the durable half of the Idempotency-Key check. The Redis record can expire or be
        // evicted while this UNIQUE row lives forever, so a key reused for a DIFFERENT payment must
        // be refused here too, not answered with the first payment. A legacy row (no stored hash)
        // or a caller without one keeps the plain replay.
        paymentRepository.findByIdempotencyKey(command.idempotencyKey)?.let { existing ->
            val stored = existing.requestHash
            if (stored != null && command.requestHash != null && stored != command.requestHash) {
                throw IdempotencyKeyReusedException()
            }
            return existing
        }

        val now = Instant.now(clock)
        val payment = SepaPayment(
            id = UUID.randomUUID(),
            idempotencyKey = command.idempotencyKey,
            requestHash = command.requestHash,
            initiationOrigin = command.initiationOrigin,
            initiator = command.initiator,
            type = command.type,
            status = SepaPaymentStatus.RECEIVED,
            debtorAccountId = command.debtorAccountId,
            debtorIban = command.debtorIban.trim(),
            debtorName = command.debtorName.trim(),
            creditorIban = command.creditorIban.trim(),
            creditorName = command.creditorName.trim(),
            creditorBic = command.creditorBic?.trim(),
            amount = command.amount,
            remittanceInfo = command.remittanceInfo?.trim(),
            endToEndId = command.endToEndId?.trim()?.ifBlank { null } ?: generateEndToEndId(),
            rejectReason = null,
            rejectDetail = null,
            submittedAt = null,
            completedAt = null,
            createdAt = now,
            updatedAt = now,
        )

        val received = paymentRepository.save(
            payment = payment,
            outboxMessage = SepaPaymentOutboxMessage(
                aggregateId = payment.id,
                eventType = PAYMENT_CREATED_EVENT,
                payload = eventPublisher.paymentCreatedPayload(payment),
                createdAt = now,
            ),
        )

        metrics.paymentSubmitted(payment.type.name.lowercase(), payment.currency)

        // ADR-0120 Phase 6 (issue #1917): Temporal is the sole orchestrator. SepaPaymentWorkflow runs
        // screening → shadow fraud scoring → scheme submission → settle; the legacy in-service flow
        // (applyScreening/scoreFraudShadow/submitToScheme) is retired. Fire-and-forget start; the
        // payment is returned RECEIVED and the workflow drives it to its terminal state.
        val stub = workflowClient.newWorkflowStub(
            SepaPaymentWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(temporalTaskQueue)
                .setWorkflowId("sepa-payment-${received.id}")
                .build(),
        )
        WorkflowClient.start(stub::process, received.id)
        return received
    }

    /**
     * @param evidencePayload when non-null, a non-repudiation record written into the outbox in the
     * SAME transaction as the transition (issue #6056). Only the `/returns` path supplies one today.
     */
    private suspend fun persistTransition(
        payment: SepaPayment,
        target: SepaPaymentStatus,
        reason: SepaRejectReason?,
        detail: String?,
        transactionId: UUID? = payment.transactionId,
        evidencePayload: String? = null,
    ): SepaPayment {
        val now = Instant.now(clock)
        val updated = payment.transitionTo(target, reason, detail, clock).let {
            if (transactionId != null) it.copy(transactionId = transactionId) else it
        }
        val statusMessage = SepaPaymentOutboxMessage(
            aggregateId = updated.id,
            eventType = PAYMENT_STATUS_CHANGED_EVENT,
            payload = eventPublisher.statusChangedPayload(payment, updated),
            createdAt = now,
        )
        val saved = if (evidencePayload == null) {
            paymentRepository.update(payment = updated, outboxMessage = statusMessage)
        } else {
            paymentRepository.updateWithEvidence(
                payment = updated,
                outboxMessage = statusMessage,
                evidenceMessage = SepaPaymentOutboxMessage(
                    aggregateId = updated.id,
                    eventType = RETURN_EVIDENCE_EVENT_TYPE,
                    payload = evidencePayload,
                    createdAt = now,
                ),
            )
        }

        val terminalOutcomes = setOf(
            SepaPaymentStatus.COMPLETED,
            SepaPaymentStatus.REJECTED,
            SepaPaymentStatus.RETURNED,
            SepaPaymentStatus.CANCELLED,
        )
        if (target in terminalOutcomes) {
            val outcome = target.name.lowercase()
            metrics.paymentCompleted(payment.type.name.lowercase(), payment.currency, outcome)
            payment.createdAt.let { start ->
                metrics.paymentProcessingDuration(
                    payment.type.name.lowercase(),
                    outcome,
                    Duration.between(start, now),
                )
            }
        }

        return saved
    }

    override suspend fun getPayment(paymentId: UUID): SepaPayment =
        paymentRepository.findById(paymentId) ?: throw SepaPaymentNotFoundException(paymentId)

    override suspend fun listPayments(query: ListSepaPaymentsQuery): List<SepaPayment> = paymentRepository.list(
        status = query.status,
        debtorAccountId = query.debtorAccountId,
        limit = query.limit.coerceIn(1, 200),
        offset = query.offset.coerceAtLeast(0),
    )

    override suspend fun transitionStatus(command: TransitionSepaPaymentStatusCommand): SepaPayment {
        // The customer reads this reason, so only the scheme's own answer may set it.
        require(command.rejectReason != SepaRejectReason.BENEFICIARY_ACCOUNT_CLOSED) {
            "BENEFICIARY_ACCOUNT_CLOSED is set only by the scheme's answer"
        }
        val payment = paymentRepository.findById(command.paymentId)
            ?: throw SepaPaymentNotFoundException(command.paymentId)

        // ADR-0374: a hold begins and ends only by what the controls answer, its case decides, or its expiry.
        val touchesHold = SepaPaymentStatus.HELD in setOf(payment.status, command.targetStatus)
        if (touchesHold || !payment.canTransitionTo(command.targetStatus)) {
            throw InvalidSepaPaymentStateTransitionException(
                "Invalid SEPA payment status transition: ${payment.status} -> ${command.targetStatus}",
            )
        }

        val updated = try {
            payment.transitionTo(command.targetStatus, command.rejectReason, command.rejectDetail, clock)
        } catch (ex: IllegalArgumentException) {
            throw InvalidSepaPaymentStateTransitionException(ex.message ?: "Invalid SEPA payment state transition")
        }

        val saved = paymentRepository.update(
            payment = updated,
            outboxMessage = SepaPaymentOutboxMessage(
                aggregateId = updated.id,
                eventType = PAYMENT_STATUS_CHANGED_EVENT,
                payload = eventPublisher.statusChangedPayload(payment, updated),
                createdAt = Instant.now(clock),
            ),
        )
        // A VALIDATED payment can hold a reservation kept for a retry. The repository refuses to reject or
        // cancel a payment that may have been sent, so a committed write here proves it was not.
        val ended = updated.status == SepaPaymentStatus.REJECTED || updated.status == SepaPaymentStatus.CANCELLED
        if (ended && payment.status == SepaPaymentStatus.VALIDATED) {
            paymentLimits.settle(saved, PaymentLimitSettlement.RELEASE).awaitSuspending()
        }
        return saved
    }

    /**
     * Handles an inbound pacs.004 payment return from the clearing simulator (ADR-0109).
     * Parses the XML, resolves the original payment by endToEndId, triggers a ledger reversal
     * in transaction-service under a durable intent. Only a proven reversal advances to RETURNED.
     */
    override suspend fun handlePaymentReturn(command: HandlePaymentReturnCommand): SepaPayment {
        val returnMsg = try {
            Pacs004Reader().read(command.pacs004Xml)
        } catch (ex: Exception) {
            throw IllegalArgumentException("Invalid pacs.004: ${ex.message}", ex)
        }

        val endToEndId = returnMsg.originalEndToEndId
            ?: throw IllegalArgumentException("pacs.004 missing OrgnlEndToEndId")

        val payment = paymentRepository.findByEndToEndId(endToEndId)
            ?: throw IllegalArgumentException("No payment found for endToEndId: $endToEndId")

        // Idempotent: already returned
        if (payment.status == SepaPaymentStatus.RETURNED) return payment

        // ADR-0111 permits a return after settlement (COMPLETED). Validate before ledger IO;
        // the domain transition itself additionally requires the resolved intent for that state.
        if (payment.status !in setOf(SepaPaymentStatus.PROCESSING, SepaPaymentStatus.COMPLETED)) {
            throw InvalidSepaPaymentStateTransitionException(
                "Payment cannot transition to RETURNED from ${payment.status}",
            )
        }
        val pending = paymentRepository.beginReturn(
            payment.id,
            SepaReturnIntent(
                originalTransactionId = payment.transactionId,
                firstReceivedAt = Instant.now(clock),
                reasonCode = returnMsg.returnReasonCode,
                actorId = command.actorId,
                actorType = command.actorType,
                correlationId = command.correlationId,
            ),
        )
        // Another request may have completed while this request waited on the aggregate lock.
        if (pending.status == SepaPaymentStatus.RETURNED) return pending
        val intent = checkNotNull(pending.returnIntent)
        val reversal = reverseReturn(pending)
        val resolved = pending.copy(
            returnIntent = intent.copy(
                resolvedAt = Instant.now(clock),
                reversalTransactionId = reversal.reversalTransactionId,
            ),
        )
        return persistTransition(
            resolved,
            SepaPaymentStatus.RETURNED,
            null,
            intent.reasonCode,
            // The resolved marker, terminal status and both outbox rows commit together (#6056).
            evidencePayload = eventPublisher.returnEvidencePayload(
                payment = resolved,
                originalEndToEndId = resolved.endToEndId,
                returnReasonCode = intent.reasonCode,
                actorId = intent.actorId,
                actorType = intent.actorType,
                correlationId = intent.correlationId,
                reversalPerformed = true,
                reversalTransactionId = reversal.reversalTransactionId,
            ),
        )
    }

    private suspend fun reverseReturn(pending: SepaPayment): ReversalOutcome {
        val intent = checkNotNull(pending.returnIntent)
        val txId = intent.originalTransactionId
            ?: unresolvedReturn(pending.id, "UNRESOLVED_ORIGINAL_TRANSACTION")
        val reversal = try {
            reversalPort.reverseTransaction(
                transactionId = txId,
                idempotencyKey = intent.idempotencyKey(pending.id),
                reason = intent.reasonCode ?: "return",
            )
        } catch (ex: ReversalUnavailableException) {
            unresolvedReturn(pending.id, "REVERSAL_UNPROVEN", ex)
        }
        if (!reversal.reversed || reversal.reversalTransactionId == null) {
            unresolvedReturn(pending.id, "REVERSAL_UNPROVEN")
        }
        return reversal
    }

    private suspend fun unresolvedReturn(paymentId: UUID, cause: String, failure: Throwable? = null): Nothing {
        paymentRepository.markReturnUnresolved(paymentId, cause)
        throw Unavailable(
            clientMessage = "Payment return requires reconciliation; repeat only the original return",
            internalDetail = "SEPA return $paymentId: $cause",
            cause = failure,
        )
    }

    private fun generateEndToEndId(): String = "E2E${clock.millis()}${(1000..9999).random()}"
}
