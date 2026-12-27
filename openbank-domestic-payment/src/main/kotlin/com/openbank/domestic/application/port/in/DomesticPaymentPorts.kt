// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.`in`

import com.openbank.domestic.application.port.out.ReservationProjectionApplyResult
import com.openbank.domestic.domain.model.DelegatedSpendReservationSnapshot
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.domain.model.InitiationOrigin
import com.openbank.domestic.domain.model.InitiatorScope
import com.openbank.domestic.domain.model.PaymentInitiator
import com.openbank.libs.domain.money.Money
import java.time.Instant
import java.util.UUID

data class CreateDomesticPaymentCommand(
    val idempotencyKey: String,
    val debtorAccountId: UUID,
    val debtorAccountNumber: String,
    val debtorBankCode: String,
    val debtorName: String,
    val creditorAccountNumber: String,
    val creditorBankCode: String,
    val creditorName: String,
    /** Built by [com.openbank.libs.domain.money.Money.parseInbound] at the REST boundary, strictly positive. */
    val amount: Money,
    val variableSymbol: String?,
    val specificSymbol: String?,
    val constantSymbol: String?,
    val messageForPayee: String?,
    val priority: DomesticPaymentPriority,
    val transferScope: DomesticTransferScope? = null,
    val technicalAccountCode: String? = null,
    val statementLabel: String?,
    val endToEndId: String?,
    val actorId: UUID? = null,
    /** Stable authenticated-principal scope (issuer + subject where available), used only for replay binding. */
    val actorScope: String? = null,
    /** Delegation grant that authorized this payment; present only together with [reservationId]. */
    val delegationId: UUID? = null,
    /** Spend reservation durably bound to this payment; present only together with [delegationId]. */
    val reservationId: UUID? = null,
    /** Trusted inbound synthetic taint, copied into the durable outbox boundary. */
    val synthetic: Boolean = false,
    /** Which debtor accounts the caller may pay from (ADR-0335 D5); resolved from the principal at the REST edge. */
    val initiatorScope: InitiatorScope = InitiatorScope.General,
    /** Opaque customer binding asserted by the verified customer-edge workload. */
    val customerSubmissionScope: String? = null,
    /** Original business submission digest supplied only when the Edge releases a mode-bound approval. */
    val originalSubmissionKeyDigest: String? = null,
    /** ADR-0400 D7: agent-origin reference, asserted only by the verified customer-edge workload. */
    val initiationOrigin: InitiationOrigin? = null,
    /** Who creates the payment, from the verified token. */
    val initiator: PaymentInitiator? = null,
) {
    init {
        require((delegationId == null) == (reservationId == null)) {
            "delegationId and reservationId must either both be present or both be absent"
        }
    }
}

/** Result of create-or-replay; lets the REST edge preserve the replay signal without trusting a cache. */
data class CreateDomesticPaymentResult(val payment: DomesticPayment, val replayed: Boolean)

data class ListDomesticPaymentsQuery(
    val status: DomesticPaymentStatus? = null,
    val debtorAccountId: UUID? = null,
    val limit: Int = 50,
    val offset: Int = 0,
)

data class TransitionDomesticPaymentStatusCommand(
    val paymentId: UUID,
    val targetStatus: DomesticPaymentStatus,
    val rejectReason: DomesticRejectReason? = null,
    val rejectDetail: String? = null,
    /** The four-eyes approval spent on this request; null when none was. */
    val consumedApprovalId: UUID? = null,
)

interface DomesticPaymentUseCase {
    suspend fun createPayment(command: CreateDomesticPaymentCommand): CreateDomesticPaymentResult
    suspend fun getPayment(paymentId: UUID): DomesticPayment
    suspend fun findCustomerSubmission(
        idempotencyKey: String,
        debtorAccountId: UUID,
        scope: String,
        originalSubmissionKeyDigest: String? = null,
    ): DomesticPayment?
    suspend fun listPayments(query: ListDomesticPaymentsQuery): List<DomesticPayment>
    suspend fun transitionStatus(command: TransitionDomesticPaymentStatusCommand): DomesticPayment
}

/**
 * Workload-only seam for the future trusted customer-edge endpoint.
 *
 * It is deliberately a separate port from [DomesticPaymentUseCase]: the existing public owner
 * endpoint cannot accidentally opt into delegated identity/context merely by populating fields on
 * [CreateDomesticPaymentCommand]. Its only REST adapter is `POST /api/v1/domestic-payments/delegated`,
 * reachable by the verified customer-edge identity alone (#16000 part 3).
 */
interface DelegatedDomesticPaymentUseCase {
    /**
     * [reservationId] is the only trusted selector supplied by the future workload adapter.
     * Actor/delegation fields on [command] are untrusted and are replaced from the durable local
     * reservation projection before fingerprinting or persistence.
     */
    suspend fun createDelegatedPayment(
        reservationId: UUID,
        command: CreateDomesticPaymentCommand,
        claim: DelegatedPaymentClaim? = null,
    ): DelegatedDomesticPaymentResult
}

/**
 * What the verified customer-edge caller asserts about a delegated payment (#16000 part 3).
 *
 * Never a source of truth: the projection is. It exists so that an edge which believes it is
 * acting for a different delegation or a different customer than the reservation records is
 * REFUSED, rather than having its belief silently replaced by the projection's tuple — a payment
 * the caller did not mean is worse than no payment.
 */
data class DelegatedPaymentClaim(val delegationId: UUID, val actingPartyId: UUID)

sealed interface DelegatedDomesticPaymentResult {
    data class Accepted(val result: CreateDomesticPaymentResult) : DelegatedDomesticPaymentResult

    /** Projection has not consumed the compacted RESERVED snapshot yet; future HTTP mapping = 425. */
    data object ReservationProjectionPending : DelegatedDomesticPaymentResult

    /** Finalizer/terminal snapshot won before create; the tombstone is permanent; future mapping = 410. */
    data object ReservationFinalizedAbsent : DelegatedDomesticPaymentResult

    /** Supplied payment context does not equal the immutable reservation tuple; future mapping = 409. */
    data class ReservationMismatch(val reason: String) : DelegatedDomesticPaymentResult

    /** Account-service could not prove debit-account ownership; retryable future mapping = 503. */
    data object AccountAuthorityUnavailable : DelegatedDomesticPaymentResult

    /**
     * The grant that bought the reservation no longer authorises this debit (ADR-0375 D1);
     * future mapping = 403, definitive, NOT retryable.
     *
     * Distinct from [AccountAuthorityUnavailable] on purpose, and the distinction is the control:
     * one says the authority was read and has been withdrawn, the other says it could not be read.
     * Collapsing them would either retry a refusal forever or refuse on an outage — and a refusal
     * on the money path is indistinguishable to the customer from a revoked mandate.
     */
    data class DelegationAuthorityWithdrawn(val reason: String) : DelegatedDomesticPaymentResult
}

interface ApplyDelegatedSpendReservationStateUseCase {
    suspend fun apply(snapshot: DelegatedSpendReservationSnapshot): ReservationProjectionApplyResult
}

interface FinalizeAbsentDelegatedSpendUseCase {
    suspend fun finalizeBefore(cutoff: Instant, limit: Int): Int
}
