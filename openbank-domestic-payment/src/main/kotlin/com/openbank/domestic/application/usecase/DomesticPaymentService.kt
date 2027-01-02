// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.usecase

import com.openbank.domestic.application.port.`in`.CreateDomesticPaymentCommand
import com.openbank.domestic.application.port.`in`.CreateDomesticPaymentResult
import com.openbank.domestic.application.port.`in`.DelegatedDomesticPaymentResult
import com.openbank.domestic.application.port.`in`.DelegatedDomesticPaymentUseCase
import com.openbank.domestic.application.port.`in`.DelegatedPaymentClaim
import com.openbank.domestic.application.port.`in`.DomesticPaymentUseCase
import com.openbank.domestic.application.port.`in`.ListDomesticPaymentsQuery
import com.openbank.domestic.application.port.`in`.TransitionDomesticPaymentStatusCommand
import com.openbank.domestic.application.port.out.AccountIdLookup
import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.DelegatedPaymentSaveOutcome
import com.openbank.domestic.application.port.out.DelegatedSpendBindingRepository
import com.openbank.domestic.application.port.out.DelegationAuthorityPort
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.workflow.DomesticPaymentRuns
import com.openbank.domestic.application.workflow.PaymentAdmissionConfig
import com.openbank.domestic.application.workflow.ScreeningRedriveConfig
import com.openbank.domestic.application.workflow.domesticPaymentWorkflowId
import com.openbank.domestic.domain.error.DomesticSchemeRules
import com.openbank.domestic.domain.model.DelegatedSpendBinding
import com.openbank.domestic.domain.model.DelegatedSpendBindingState
import com.openbank.domestic.domain.model.DelegatedSpendReservationSnapshot
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.domain.model.InitiatorScope
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.fincrime.admission.AdmissionDecision
import com.openbank.libs.fincrime.admission.DelegationAuthorityFacts
import com.openbank.libs.fincrime.admission.DelegationFactsLookup
import com.openbank.libs.fincrime.admission.StepOutcome
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.client.WorkflowClient
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

// #10911/#11059 phase 3 (money-path): extends the libs-domain base so libs-runtime's
// ResourceNotFoundExceptionMapper handles the 404 (default code "NOT_FOUND", matching the
// deleted local DomesticPaymentNotFoundMapper's ErrorCode.NOT_FOUND.code byte for byte). See
// DomesticPaymentExceptionMapperEquivalenceTest.
class DomesticPaymentNotFoundException(paymentId: UUID) :
    ResourceNotFoundException("Domestic payment not found: $paymentId")

// Same as above, mapped 409 by ResourceConflictExceptionMapper (default code "CONFLICT",
// matching the deleted local InvalidDomesticPaymentStateTransitionMapper byte for byte).
class InvalidDomesticPaymentStateTransitionException(message: String) : ResourceConflictException(message)
class DomesticPaymentIdempotencyConflictException :
    RuntimeException(
        "Idempotency-Key is already bound to another domestic payment request",
    )

@Suppress("TooManyFunctions", "LongParameterList")
@ApplicationScoped
class DomesticPaymentService(
    private val paymentRepository: DomesticPaymentRepository,
    private val delegatedSpendBindingRepository: DelegatedSpendBindingRepository,
    private val eventPublisher: DomesticPaymentEventPublisher,
    private val accountLookupPort: AccountLookupPort,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-domestic-payments")
    private val temporalTaskQueue: String,
    private val workflowClient: WorkflowClient,
    private val clock: Clock,
) : DomesticPaymentUseCase,
    DelegatedDomesticPaymentUseCase {

    @Inject
    constructor(
        paymentRepository: DomesticPaymentRepository,
        delegatedSpendBindingRepository: DelegatedSpendBindingRepository,
        eventPublisher: DomesticPaymentEventPublisher,
        accountLookupPort: AccountLookupPort,
        metrics: DomainMetrics,
        @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-domestic-payments")
        temporalTaskQueue: String,
        workflowClient: WorkflowClient,
    ) : this(
        paymentRepository,
        delegatedSpendBindingRepository,
        eventPublisher,
        accountLookupPort,
        metrics,
        temporalTaskQueue,
        workflowClient,
        Clock.systemUTC(),
    )

    /** A field for the same reason as [delegationAuthorityPort]. */
    @Inject
    lateinit var paymentLimits: PaymentLimitGuard

    /**
     * Field injection, not a constructor parameter, and that is forced rather than stylistic:
     * `config/detekt/detekt.yml` sets `constructorThreshold: 9` and `LongParameterList` fires AT
     * the threshold, so a tenth parameter fails the gate. Same remedy as `LoanStageEventConsumer`
     * and `VopRateLimitFilter`.
     *
     * A test that drives the delegated path must assign it; one that does not reach that path
     * never touches it.
     */
    @Inject
    lateinit var delegationAuthorityPort: DelegationAuthorityPort

    /**
     * Whether payment admission owns RECEIVED on this rail. Field-injected so neither constructor,
     * nor any test that calls one, changes shape; the initial value is what a hand-built service
     * gets, and the container replaces it.
     */
    @Inject
    var admission: PaymentAdmissionConfig = PaymentAdmissionConfig(enabled = false)

    /** The re-drive budget, to tell a payment the re-drive will still pick up from one it will not. */
    @Inject
    var redrive: ScreeningRedriveConfig = ScreeningRedriveConfig(maxAttempts = DEFAULT_REDRIVE_MAX_ATTEMPTS)

    private val log = Logger.getLogger(DomesticPaymentService::class.java)

    companion object {
        private const val DEFAULT_REDRIVE_MAX_ATTEMPTS = 5
        private const val PAYMENT_CREATED_EVENT = "domestic.payment.created"
        private const val PAYMENT_STATUS_CHANGED_EVENT = "domestic.payment.status-changed"

        private const val OWN_BANK_CODE = "0000"
        private const val IDEMPOTENCY_KEY_MAX_LENGTH = 128
        private const val DELEGATED_ACTOR_SCOPE_PREFIX = "openbank:delegated-spend:v1"

        /** The capability the authority step is asked about; never a default. */
        private const val CAPABILITY_INITIATE_PAYMENT = "ACCOUNT_INITIATE_PAYMENT"

        private val TERMINAL_STATUSES = setOf(
            DomesticPaymentStatus.SETTLED,
            DomesticPaymentStatus.REJECTED,
            DomesticPaymentStatus.RETURNED,
            DomesticPaymentStatus.CANCELLED,
        )
    }

    /** Derive transferScope server-side — never trust the value from the client. */
    private suspend fun deriveTransferScope(
        creditorBankCode: String,
        creditorIban: String,
        debitOwnerPartyId: UUID?,
    ): DomesticTransferScope {
        if (creditorBankCode.trim() != OWN_BANK_CODE) return DomesticTransferScope.EXTERNAL
        val creditorPartyId = accountLookupPort.findPartyByIban(creditorIban)
        return when {
            creditorPartyId == null -> DomesticTransferScope.INTERNAL_CLIENT
            creditorPartyId == debitOwnerPartyId -> DomesticTransferScope.OWN_ACCOUNTS
            else -> DomesticTransferScope.INTERNAL_CLIENT
        }
    }

    override suspend fun createPayment(command: CreateDomesticPaymentCommand): CreateDomesticPaymentResult {
        require(command.delegationId == null && command.reservationId == null) {
            "The public domestic-payment use case accepts owner-funded payments only"
        }
        DomesticSchemeRules.requireSchemeCurrency(command.amount)
        // ADR-0335 D5: a scoped initiator pays only from its configured account; an undeclared
        // machine pays from none. Before anything is persisted or any key is claimed.
        if (!command.initiatorScope.permits(command.debtorAccountId)) {
            throw InitiatorScopeViolationException(command.debtorAccountId)
        }
        if (command.initiatorScope is InitiatorScope.Scoped || command.initiatorScope is InitiatorScope.ThirdParty) {
            val normalized = DomesticPaymentRequestFingerprint.normalize(command)
            val debtorIban = CzechDomesticIban.fromAccountNumber(
                accountNumber = normalized.debtorAccountNumber,
                bankCode = normalized.debtorBankCode,
            ) ?: throw InitiatorScopeViolationException(command.debtorAccountId)
            val debtor = accountLookupPort.findAccountIdByIban(debtorIban)
            if (debtor !is AccountIdLookup.Found || debtor.accountId != command.debtorAccountId) {
                throw InitiatorScopeViolationException(command.debtorAccountId)
            }
        }
        return checkNotNull(
            createPaymentInternal(
                command = command,
                delegated = false,
                debitOwnerPartyId = command.actorId,
            ).acceptedOrNull(),
        ) {
            "Owner-funded creation cannot depend on a delegated reservation projection"
        }
    }

    override suspend fun createDelegatedPayment(
        reservationId: UUID,
        command: CreateDomesticPaymentCommand,
        claim: DelegatedPaymentClaim?,
    ): DelegatedDomesticPaymentResult {
        require(command.originalSubmissionKeyDigest == null) {
            "Original submission digest is supported only for customer-edge approval releases"
        }
        DomesticSchemeRules.requireSchemeCurrency(command.amount)
        val binding = delegatedSpendBindingRepository.findByReservationId(reservationId)
            ?: return DelegatedDomesticPaymentResult.ReservationProjectionPending
        if (binding.bindingState == DelegatedSpendBindingState.FINALIZED_ABSENT) {
            return DelegatedDomesticPaymentResult.ReservationFinalizedAbsent
        }

        val snapshot = binding.snapshot
        if (claim != null && claim.delegationId != snapshot.delegationId) {
            return DelegatedDomesticPaymentResult.ReservationMismatch("delegationId does not match the reservation")
        }
        if (claim != null && claim.actingPartyId != snapshot.granteePartyId) {
            return DelegatedDomesticPaymentResult.ReservationMismatch(
                "acting party is not the reservation grantee",
            )
        }
        val normalizedCommand = DomesticPaymentRequestFingerprint.normalize(command)
        val debtorIban = CzechDomesticIban.fromAccountNumber(
            accountNumber = normalizedCommand.debtorAccountNumber,
            bankCode = normalizedCommand.debtorBankCode,
        ) ?: return DelegatedDomesticPaymentResult.ReservationMismatch(
            "Debtor account coordinates are not a canonical Czech account",
        )
        val resolvedAccountId = (accountLookupPort.findAccountIdByIban(debtorIban) as? AccountIdLookup.Found)?.accountId
            ?: return DelegatedDomesticPaymentResult.AccountAuthorityUnavailable
        if (resolvedAccountId != snapshot.resourceId) {
            return DelegatedDomesticPaymentResult.ReservationMismatch(
                "Debtor account coordinates do not resolve to the reserved account",
            )
        }
        // ONE read answers all three questions below: who owns the account, whether that owner is
        // the grantor the reservation names, and whether the actor's authority is still live. They
        // used to come from two different endpoints, so the owner the authority step compared and
        // the owner the write-time proof compares could differ — a window nothing observed. It
        // also removes a round trip from a path that already calls account-service three times.
        val authority = delegationAuthorityPort.factsFor(snapshot.resourceId, snapshot.granteePartyId)
        val resolvedOwnerPartyId = (authority as? DelegationFactsLookup.Available)?.ownerPartyId
            ?: return DelegatedDomesticPaymentResult.AccountAuthorityUnavailable
        if (resolvedOwnerPartyId != snapshot.grantorPartyId) {
            return DelegatedDomesticPaymentResult.ReservationMismatch(
                "Reserved account owner does not equal the delegation grantor",
            )
        }

        refuseUnlessBoundReplay(authority, binding, normalizedCommand.idempotencyKey)?.let { return it }

        val trustedCommand = normalizedCommand.copy(
            debtorAccountId = snapshot.resourceId,
            actorId = snapshot.granteePartyId,
            actorScope = "$DELEGATED_ACTOR_SCOPE_PREFIX:${snapshot.granteePartyId}",
            delegationId = snapshot.delegationId,
            reservationId = snapshot.reservationId,
            customerSubmissionScope = null,
        )
        return createPaymentInternal(
            command = trustedCommand,
            delegated = true,
            // Carry the independently resolved owner into the repository. Its binding-row lock
            // compares this proof with the stored grantor before any write can commit.
            debitOwnerPartyId = resolvedOwnerPartyId,
        )
    }

    /**
     * A withdrawn authority refuses a NEW debit, never the replay of one already made. A BOUND
     * binding whose payment is exactly the one this idempotency key names is that replay: the
     * money moved while the grant was live, and answering WITHDRAWN would tell the caller that a
     * committed payment did not happen. Any other request against a BOUND reservation (a new key)
     * is still decided, so revocation keeps refusing everything it is meant to refuse. The replay
     * itself is still fingerprint-checked by [createPaymentInternal].
     */
    private suspend fun refuseUnlessBoundReplay(
        lookup: DelegationFactsLookup,
        binding: DelegatedSpendBinding,
        idempotencyKey: String,
    ): DelegatedDomesticPaymentResult? {
        val replayOfBoundPayment = binding.bindingState == DelegatedSpendBindingState.BOUND &&
            paymentRepository.findByIdempotencyKey(idempotencyKey)?.id == binding.paymentId
        return if (replayOfBoundPayment) null else refuseDelegatedAuthority(lookup, binding.snapshot)
    }

    /**
     * ADR-0375 D1 — re-ask the authority at CREATE time, and not because the reservation might be
     * forged.
     *
     * The reservation proves authority AS IT WAS AT RESERVE TIME:
     * `SpendReservationService.evaluateLockedGrant` checks the resource type and
     * `ACCOUNT_INITIATE_PAYMENT` under a row lock. What nothing re-checks is the interval since.
     * `DelegationService.revoke` emits `DelegationRevoked` and releases no reservation — there is
     * no revoke-to-release wiring anywhere — and `SpendReservation` carries no TTL, so a RESERVED
     * row persists until it is confirmed or released. The window is therefore unbounded, and a
     * grant revoked inside it leaves a reservation that still buys this payment.
     *
     * Returns the refusal to propagate, or null to proceed. Unavailable is NOT a refusal: it maps
     * to the existing retryable result, because an outage must not read to the customer like a
     * withdrawn mandate.
     */
    private fun refuseDelegatedAuthority(
        lookup: DelegationFactsLookup,
        snapshot: DelegatedSpendReservationSnapshot,
    ): DelegatedDomesticPaymentResult? {
        // The owner is NOT a parameter: it travels inside the lookup, so this cannot be called
        // with an owner from a different read than the grants it decides against.
        val outcome = DelegationAuthorityFacts.outcome(
            lookup = lookup,
            accountId = snapshot.resourceId,
            actorPartyId = snapshot.granteePartyId,
            requiredCapability = CAPABILITY_INITIATE_PAYMENT,
            now = OffsetDateTime.now(clock),
        )
        return when {
            outcome is StepOutcome.Unavailable -> DelegatedDomesticPaymentResult.AccountAuthorityUnavailable
            outcome is StepOutcome.Decided && outcome.decision == AdmissionDecision.ALLOW -> null
            outcome is StepOutcome.Decided ->
                DelegatedDomesticPaymentResult.DelegationAuthorityWithdrawn(outcome.reason.value)
            // The step is bound and always applies on this path, so no other outcome can occur.
            // Refused rather than defaulted: treating an unexpected outcome as a pass is the shape
            // that admits a payment no control decided on.
            else -> DelegatedDomesticPaymentResult.AccountAuthorityUnavailable
        }
    }

    private suspend fun createPaymentInternal(
        command: CreateDomesticPaymentCommand,
        delegated: Boolean,
        debitOwnerPartyId: UUID?,
    ): DelegatedDomesticPaymentResult {
        require(command.idempotencyKey.isNotBlank()) { "Idempotency-Key header is required" }
        require(command.idempotencyKey.length <= IDEMPOTENCY_KEY_MAX_LENGTH) {
            "Idempotency-Key must be at most $IDEMPOTENCY_KEY_MAX_LENGTH characters"
        }
        if (!command.initiatorScope.permitsKey(command.idempotencyKey)) {
            throw InitiatorScopeViolationException(command.debtorAccountId)
        }
        val normalized = DomesticPaymentRequestFingerprint.normalize(command)
        val requestFingerprint = DomesticPaymentRequestFingerprint.sha256(normalized)

        paymentRepository.findByIdempotencyKey(normalized.idempotencyKey)?.let { existing ->
            verifyReplay(existing, requestFingerprint, normalized)
            return DelegatedDomesticPaymentResult.Accepted(CreateDomesticPaymentResult(existing, replayed = true))
        }

        val transferScope = deriveTransferScope(
            creditorBankCode = normalized.creditorBankCode,
            creditorIban = normalized.creditorAccountNumber,
            debitOwnerPartyId = debitOwnerPartyId,
        )
        val technicalAccountCode = normalized.technicalAccountCode
        require(transferScope != DomesticTransferScope.TECHNICAL_ACCOUNT || !technicalAccountCode.isNullOrBlank()) {
            "technicalAccountCode is required for TECHNICAL_ACCOUNT"
        }

        val payment = buildReceivedPayment(normalized, requestFingerprint, transferScope, technicalAccountCode)

        val createdMessage = createdOutboxMessage(payment, normalized.synthetic)
        val saveOutcome = if (delegated) {
            paymentRepository.saveDelegated(
                payment = payment,
                outboxMessage = createdMessage,
                boundAt = Instant.now(clock),
                debitOwnerPartyId = checkNotNull(debitOwnerPartyId),
            )
        } else {
            DelegatedPaymentSaveOutcome.Created(paymentRepository.save(payment, createdMessage))
        }
        val received = when (saveOutcome) {
            is DelegatedPaymentSaveOutcome.Created -> saveOutcome.payment

            is DelegatedPaymentSaveOutcome.Replayed -> saveOutcome.payment

            DelegatedPaymentSaveOutcome.ProjectionMissing ->
                return DelegatedDomesticPaymentResult.ReservationProjectionPending

            DelegatedPaymentSaveOutcome.FinalizedAbsent ->
                return DelegatedDomesticPaymentResult.ReservationFinalizedAbsent

            is DelegatedPaymentSaveOutcome.TupleMismatch ->
                return DelegatedDomesticPaymentResult.ReservationMismatch(saveOutcome.reason)
        }

        // A concurrent request may have won the unique idempotency-key insert after our fast-path
        // lookup. The repository returns that winner after rolling back the losing transaction, so
        // no duplicate outbox entry exists. It is still a replay only when the durable fingerprints
        // match; a different or legacy-null binding fails closed.
        if (received.id != payment.id) {
            verifyReplay(received, requestFingerprint, normalized)
            return DelegatedDomesticPaymentResult.Accepted(CreateDomesticPaymentResult(received, replayed = true))
        }

        metrics.paymentSubmitted("domestic", payment.currency)

        // ADR-0120 Phase 6 (issue #1917): Temporal is the sole orchestrator. DomesticPaymentWorkflow runs
        // screening → shadow fraud scoring → scheme submission → settle; the legacy in-service flow
        // (applyScreening/applyFraudGate/submitToScheme/attemptSettlement) is retired. Fire-and-forget
        // start; the payment is returned RECEIVED and the workflow drives it to its terminal state.
        startWorkflow(received)
        return DelegatedDomesticPaymentResult.Accepted(CreateDomesticPaymentResult(received, replayed = false))
    }

    private fun createdOutboxMessage(payment: DomesticPayment, synthetic: Boolean): OutboxMessage = OutboxMessage(
        aggregateId = payment.id,
        eventType = PAYMENT_CREATED_EVENT,
        payload = eventPublisher.paymentCreatedPayload(payment),
        synthetic = synthetic,
    )

    private fun startWorkflow(payment: DomesticPayment) {
        DomesticPaymentRuns(workflowClient, temporalTaskQueue).start(payment.id, chainOn = payment.admissionRequired)
    }

    private fun DelegatedDomesticPaymentResult.acceptedOrNull(): CreateDomesticPaymentResult? =
        (this as? DelegatedDomesticPaymentResult.Accepted)?.result

    private fun verifyReplay(
        existing: DomesticPayment,
        requestFingerprint: String,
        command: CreateDomesticPaymentCommand,
    ) {
        // ADR-0400 D7: a legacy row has no fingerprint, so the origin is compared on its own too.
        if (existing.initiationOrigin != command.initiationOrigin ||
            existing.initiatedByPsd2 != (command.initiatorScope is InitiatorScope.ThirdParty)
        ) {
            throw DomesticPaymentIdempotencyConflictException()
        }
        if (existing.requestFingerprint != requestFingerprint ||
            existing.customerSubmissionScope != command.customerSubmissionScope ||
            existing.originalSubmissionKeyDigest != command.originalSubmissionKeyDigest
        ) {
            throw DomesticPaymentIdempotencyConflictException()
        }
    }

    /** Assemble the initial RECEIVED payment from the validated command. */
    private fun buildReceivedPayment(
        command: CreateDomesticPaymentCommand,
        requestFingerprint: String,
        transferScope: DomesticTransferScope,
        technicalAccountCode: String?,
    ): DomesticPayment {
        val now = Instant.now(clock)
        return DomesticPayment(
            id = UUID.randomUUID(),
            idempotencyKey = command.idempotencyKey,
            status = DomesticPaymentStatus.RECEIVED,
            debtorAccountId = command.debtorAccountId,
            debtorAccountNumber = command.debtorAccountNumber,
            debtorBankCode = command.debtorBankCode,
            debtorName = command.debtorName,
            creditorAccountNumber = command.creditorAccountNumber,
            creditorBankCode = command.creditorBankCode,
            creditorName = command.creditorName,
            amount = command.amount,
            variableSymbol = command.variableSymbol,
            specificSymbol = command.specificSymbol,
            constantSymbol = command.constantSymbol,
            messageForPayee = command.messageForPayee,
            priority = command.priority,
            transferScope = transferScope,
            technicalAccountCode = technicalAccountCode,
            statementLabel = command.statementLabel,
            endToEndId = command.endToEndId ?: generateEndToEndId(command.priority),
            initiatedByPartyId = command.actorId,
            initiator = command.initiator,
            initiatedByPsd2 = command.initiatorScope is InitiatorScope.ThirdParty,
            admissionRequired = admission.enabled,
            requestFingerprint = requestFingerprint,
            customerSubmissionScope = command.customerSubmissionScope,
            originalSubmissionKeyDigest = command.originalSubmissionKeyDigest,
            initiationOrigin = command.initiationOrigin,
            delegationId = command.delegationId,
            reservationId = command.reservationId,
            rejectReason = null,
            rejectDetail = null,
            submittedAt = null,
            settledAt = null,
            createdAt = now,
            updatedAt = now,
        )
    }

    override suspend fun getPayment(paymentId: UUID): DomesticPayment =
        paymentRepository.findById(paymentId) ?: throw DomesticPaymentNotFoundException(paymentId)

    override suspend fun findCustomerSubmission(
        idempotencyKey: String,
        debtorAccountId: UUID,
        scope: String,
        originalSubmissionKeyDigest: String?,
    ): DomesticPayment? = paymentRepository.findCustomerSubmission(
        idempotencyKey,
        debtorAccountId,
        scope,
        originalSubmissionKeyDigest,
    )

    override suspend fun listPayments(query: ListDomesticPaymentsQuery): List<DomesticPayment> = paymentRepository.list(
        status = query.status,
        debtorAccountId = query.debtorAccountId,
        limit = query.limit.coerceIn(1, 200),
        offset = query.offset.coerceAtLeast(0),
    )

    override suspend fun transitionStatus(command: TransitionDomesticPaymentStatusCommand): DomesticPayment {
        val payment = paymentRepository.findById(command.paymentId)
            ?: throw DomesticPaymentNotFoundException(command.paymentId)

        admissionRefusal(payment, command.targetStatus)?.let {
            throw InvalidDomesticPaymentStateTransitionException(it)
        }

        if (!payment.canTransitionTo(command.targetStatus)) {
            throw InvalidDomesticPaymentStateTransitionException(
                "Invalid domestic payment status transition: ${payment.status} -> ${command.targetStatus}",
            )
        }

        val updated = try {
            payment.transitionTo(command.targetStatus, command.rejectReason, command.rejectDetail, clock)
        } catch (ex: IllegalArgumentException) {
            throw InvalidDomesticPaymentStateTransitionException(
                ex.message ?: "Invalid domestic payment state transition",
            )
        }

        val statusChanged = OutboxMessage(
            aggregateId = updated.id,
            eventType = PAYMENT_STATUS_CHANGED_EVENT,
            payload = eventPublisher.statusChangedPayload(payment, updated),
        )
        // #19365: before the scheme accepts, an operator reject or cancel uses the same
        // dispatch-marker check as the automatic rejection. The plain update ignores the
        // marker, so a payment that may already be on the wire could be recorded as refused.
        // SENT_TO_CLEARING means the scheme accepted it. Runbook 0032 P4 then rejects a
        // payee-unresolved payment, and the marker stays set.
        val endsPayment = command.targetStatus == DomesticPaymentStatus.REJECTED ||
            command.targetStatus == DomesticPaymentStatus.CANCELLED
        val endsBeforeAcceptance = endsPayment && payment.status != DomesticPaymentStatus.SENT_TO_CLEARING
        val saved = persistTransition(payment.id, updated, statusChanged, command, endsBeforeAcceptance)
        // The write above succeeds only for a payment that was never sent.
        if (endsBeforeAcceptance) paymentLimits.release(saved)

        // Only paymentSubmitted() was ever called for this rail (createPayment, above) --
        // paymentCompleted()/paymentProcessingDuration() had no call site anywhere in this file, so
        // openbank_payments_completed_total{type="domestic",...} and
        // openbank_payment_processing_duration_seconds{type="domestic",...} could never have a
        // sample regardless of how much domestic-payment traffic occurred (issue #5049). "settled"
        // matches sepa-instant's existing convention for the same terminal concept -- both are
        // covered by openbank-payment-sla's outcome=~"completed|settled" already, so no dashboard
        // change is needed to read it. Recorded only after the write commits, so a refused
        // reject of a dispatched payment is not counted as completed.
        if (saved.status in TERMINAL_STATUSES) {
            val outcome = when (saved.status) {
                DomesticPaymentStatus.SETTLED -> "settled"
                else -> saved.status.name.lowercase()
            }
            metrics.paymentCompleted("domestic", saved.currency, outcome)
            metrics.paymentProcessingDuration(
                "domestic",
                outcome,
                Duration.between(saved.createdAt, Instant.now(clock)),
            )
        }
        return saved
    }

    private suspend fun persistTransition(
        paymentId: UUID,
        updated: DomesticPayment,
        statusChanged: OutboxMessage,
        command: TransitionDomesticPaymentStatusCommand,
        endsPayment: Boolean,
    ): DomesticPayment = try {
        if (endsPayment) {
            paymentRepository.endIfUndispatched(updated, statusChanged, command.consumedApprovalId)
        } else {
            command.consumedApprovalId
                ?.let { paymentRepository.updateUnderApproval(updated, statusChanged, it) }
                ?: paymentRepository.update(updated, statusChanged)
        }
    } catch (ex: IllegalStateException) {
        if (ex.message.orEmpty().contains("was claimed")) {
            throw InvalidDomesticPaymentStateTransitionException(
                "Domestic payment $paymentId may already have been sent to the scheme",
            )
        }
        throw ex
    }

    /**
     * ADR-0374 D13: why the status endpoint may not make this move, or null when it may.
     *
     * Leaving HELD is the admission chain's and the case decision's alone. So is leaving RECEIVED, with
     * the chain on or for a payment that only admission admits, for as long as something can still act on
     * the payment: a status written here restarts no workflow, so it would move a payment past controls
     * that never ran, or orphan the run working on it.
     *
     * "As long as something can still act" is the part that has an end. A RECEIVED payment whose
     * re-drive budget is spent and which has no open run is picked up by nothing, ever, so refusing
     * it here too would leave it with no exit at all. That payment may be ended by an operator,
     * REJECTED or CANCELLED and nothing else: an operator may refuse a payment admission never
     * finished with, and may not wave it through.
     *
     * With the chain off a RECEIVED payment that was not created for admission has every exit its status allows.
     */
    private suspend fun admissionRefusal(payment: DomesticPayment, target: DomesticPaymentStatus): String? {
        val owned = "A ${payment.status} domestic payment leaves that status only through payment admission"
        val decidedByChain = admission.enabled || payment.admissionRequired
        return when {
            payment.status == DomesticPaymentStatus.HELD -> owned
            payment.status != DomesticPaymentStatus.RECEIVED || !decidedByChain -> null
            paymentRepository.redriveAttempts(payment.id) < redrive.maxAttempts ->
                "$owned; its re-drive has attempts left"
            hasOpenRun(payment.id) -> "$owned; a workflow run is open for it"
            target != DomesticPaymentStatus.REJECTED && target != DomesticPaymentStatus.CANCELLED ->
                "A RECEIVED domestic payment that admission no longer acts on may only be REJECTED or CANCELLED"
            else -> null
        }
    }

    /**
     * Whether Temporal has an open run for the payment. Anything short of a clear "no" counts as
     * open: when Temporal cannot be asked, the endpoint refuses rather than risk orphaning a run.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun hasOpenRun(paymentId: UUID): Boolean = withContext(Dispatchers.IO) {
        try {
            val described = workflowClient.workflowServiceStubs.blockingStub().describeWorkflowExecution(
                DescribeWorkflowExecutionRequest.newBuilder()
                    .setNamespace(workflowClient.options.namespace)
                    .setExecution(
                        WorkflowExecution.newBuilder().setWorkflowId(domesticPaymentWorkflowId(paymentId)).build(),
                    )
                    .build(),
            )
            described.workflowExecutionInfo.status == WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING
        } catch (ex: StatusRuntimeException) {
            if (ex.status.code == Status.Code.NOT_FOUND) {
                false
            } else {
                log.warnf(ex, "Could not establish whether payment %s has an open run; treating it as open", paymentId)
                true
            }
        } catch (ex: Exception) {
            log.warnf(ex, "Could not establish whether payment %s has an open run; treating it as open", paymentId)
            true
        }
    }

    private fun generateEndToEndId(priority: DomesticPaymentPriority): String =
        "DOM${priority.name.take(1)}${clock.millis()}${(1000..9999).random()}"
}

/** ADR-0335 D5: the caller may not pay from this debtor account (403). */
class InitiatorScopeViolationException(debtorAccountId: java.util.UUID) :
    RuntimeException("Caller may not initiate a payment from debtor account $debtorAccountId")
