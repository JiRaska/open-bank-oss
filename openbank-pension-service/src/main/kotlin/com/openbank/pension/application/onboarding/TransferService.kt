// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.application.onboarding

import com.openbank.pension.application.port.out.FundAdministrationPort
import com.openbank.pension.application.port.out.ParticipantNotifier
import com.openbank.pension.application.port.out.PensionContractRepository
import com.openbank.pension.application.port.out.Redemption
import com.openbank.pension.application.port.out.TransferInBookingPort
import com.openbank.pension.application.usecase.ParticipantNotices
import com.openbank.pension.domain.model.ContractStatus
import com.openbank.pension.domain.onboarding.OnboardingStatus
import com.openbank.pension.domain.pack.JurisdictionPackRegistry
import com.openbank.pension.domain.transfer.Compensation
import com.openbank.pension.domain.transfer.Counterparty
import com.openbank.pension.domain.transfer.FundsArrival
import com.openbank.pension.domain.transfer.IncentiveHistoryEntry
import com.openbank.pension.domain.transfer.TransferDirection
import com.openbank.pension.domain.transfer.TransferOrigin
import com.openbank.pension.domain.transfer.TransferRequest
import com.openbank.pension.domain.transfer.TransferStatus
import com.openbank.pension.domain.transfer.TransferTerms
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

data class TransferOutCommand(
    val contractId: UUID,
    /** The participant (customer-initiated) or null when the receiving provider asks on their behalf. */
    val partyId: UUID?,
    val receiving: Counterparty,
    val challengeId: String?,
)

/**
 * Transfer-in and transfer-out between providers (ADR-0334 §4 step 3) — the client entry points and
 * the idempotent callbacks the transfer workflows run as activities.
 */
@Suppress("TooManyFunctions", "LongParameterList")
class TransferService(
    private val transfers: TransferRequestRepository,
    private val applications: OnboardingApplicationRepository,
    private val contracts: PensionContractRepository,
    private val packs: JurisdictionPackRegistry,
    private val counterparties: TransferCounterpartyPort,
    private val funds: FundAdministrationPort,
    private val signatures: SignatureVerificationPort,
    private val orchestrator: PensionOrchestrator,
    private val onboarding: OnboardingService,
    private val transferInBooking: TransferInBookingPort,
    private val tx: TransactionRunner,
    private val clock: Clock,
    private val notifier: ParticipantNotifier,
) {

    /**
     * Every transfer write goes through here. When a write MOVES the transfer into a status the
     * participant hears about (#12379), the notice follows the stored write — informational, its
     * outcome never undoes the step. A rewrite in the same status (a retried activity) is silent.
     */
    private suspend fun persist(transfer: TransferRequest): TransferRequest {
        val before = transfers.findById(transfer.id)?.status
        val saved = transfers.save(transfer)
        if (saved.status != before && saved.status in ParticipantNotices.NOTIFIED_TRANSFER_STATUSES) {
            ParticipantNotices.send(notifier, ParticipantNotices.transferStatus(saved))
        }
        return saved
    }

    private companion object {
        const val MAX_LIST = 100
    }

    private fun today(): LocalDate = LocalDate.now(clock)
    private fun now() = clock.instant()

    suspend fun get(id: UUID, partyId: UUID?): TransferRequest {
        val transfer = transfers.findById(id) ?: throw OnboardingNotFoundException("transfer request", id)
        if (partyId != null && transfer.partyId != partyId) throw OnboardingNotFoundException("transfer request", id)
        return transfer
    }

    suspend fun list(status: TransferStatus?, limit: Int): List<TransferRequest> = transfers.findByStatus(status, limit)

    /**
     * The participant's own transfers in either direction, newest first; `pendingOnly` keeps those
     * not yet ended (a provider's request awaiting their consent among them).
     */
    suspend fun listForParticipant(
        partyId: UUID,
        direction: TransferDirection?,
        pendingOnly: Boolean,
        limit: Int,
    ): List<TransferRequest> {
        require(limit in 1..MAX_LIST) { "limit must be between 1 and $MAX_LIST" }
        val statuses = if (pendingOnly) TransferStatus.entries.filterNot { it.terminal }.toSet() else null
        return transfers.findByParty(partyId, direction, statuses, limit)
    }

    // --- transfer-out: entry ------------------------------------------------------------------

    /**
     * Validates and records a transfer-out, then starts its workflow. A participant's request must
     * be SCA-signed and may name only their own contract; a receiving provider's request is relayed
     * by an operator and carries no participant signature (the receiving provider holds it).
     */
    suspend fun requestTransferOut(command: TransferOutCommand): TransferRequest {
        val contract = contracts.findById(command.contractId)
            ?: throw OnboardingNotFoundException("transfer contract", command.contractId)
        if (command.partyId != null && contract.participantPartyId != command.partyId) {
            throw OnboardingNotFoundException("transfer contract", command.contractId)
        }
        check(contract.status == ContractStatus.ACTIVE || contract.status == ContractStatus.SUSPENDED) {
            "a ${contract.status} contract cannot be transferred out"
        }
        val pack = packs.pinned(contract.jurisdiction, contract.productLine, contract.packVersion)
        check(pack.transfer.allowed) { "this pack does not allow a transfer-out" }
        check(
            transfers.findByContract(contract.id).none {
                it.direction == TransferDirection.OUT && !it.status.terminal
            },
        ) {
            "a transfer-out of this contract is already in progress"
        }
        val origin = if (command.partyId != null) TransferOrigin.PARTICIPANT else TransferOrigin.RECEIVING_PROVIDER
        if (origin == TransferOrigin.PARTICIPANT) {
            val challenge =
                requireNotNull(command.challengeId?.takeIf { it.isNotBlank() }) { "scaChallengeId is required" }
            verifyConsent(contract.participantPartyId, challenge, outRef(contract.id, command.receiving))
        }
        val request = TransferRequest.request(
            direction = TransferDirection.OUT,
            origin = origin,
            contractId = contract.id,
            partyId = contract.participantPartyId,
            counterparty = command.receiving,
            currency = pack.currency,
            signatureRef = command.challengeId,
            deadline = TransferTerms.deadline(pack.transfer, today()),
            now = now(),
        )
        val saved = persist(request)
        if (saved.status == TransferStatus.REQUESTED) orchestrator.startTransferOut(saved.id)
        return saved
    }

    /**
     * The participant's SCA consent to a transfer-out a receiving provider requested. Without it
     * the request never leaves AWAITING_CONSENT and nothing is valued, sold or paid.
     */
    suspend fun consentTransferOut(id: UUID, partyId: UUID, challengeId: String): TransferRequest {
        val transfer = get(id, partyId)
        check(transfer.status == TransferStatus.AWAITING_CONSENT) {
            "transfer $id is ${transfer.status}, not awaiting consent"
        }
        verifyConsent(partyId, challengeId, outRef(transfer.contractId, transfer.counterparty) + ":$id")
        val saved = persist(transfer.consented(challengeId, now()))
        orchestrator.startTransferOut(saved.id)
        return saved
    }

    /**
     * The participant withdraws a transfer-out (their own request, or their consent to a
     * provider's) before it executes. SCA-signed over THIS transfer. A retry of a completed
     * withdrawal answers the CANCELLED transfer unchanged and spends no challenge; once valuation
     * has begun it is refused (409) and the workflow carries on.
     *
     * A concurrent valuation loses or wins on the repository's optimistic version: if the
     * withdrawal lands first, the workflow's valuate step finds CANCELLED and ends without selling.
     */
    suspend fun withdrawTransferOut(id: UUID, partyId: UUID, challengeId: String): TransferRequest {
        val transfer = get(id, partyId)
        check(transfer.direction == TransferDirection.OUT) { "transfer $id is not a transfer-out" }
        if (transfer.withdrawnByParticipant) return transfer
        check(transfer.status == TransferStatus.AWAITING_CONSENT || transfer.status == TransferStatus.REQUESTED) {
            "transfer $id is ${transfer.status}: it can no longer be withdrawn"
        }
        verifyConsent(partyId, challengeId, "pension-transfer-withdraw:$id")
        return persist(transfer.withdrawn(now()))
    }

    /** Binds the challenge to this contract and THIS receiving contract — never reusable elsewhere. */
    private fun outRef(contractId: UUID, receiving: Counterparty) =
        "pension-transfer-out:$contractId:${receiving.providerId}:${receiving.contractNumber}"

    private suspend fun verifyConsent(partyId: UUID, challengeId: String, operationRef: String) {
        if (signatures.verify(partyId, challengeId, null, operationRef) != SignatureOutcome.VERIFIED) {
            throw SignatureRejectedException("the SCA challenge was not verified")
        }
    }

    // --- transfer-in: counterparty callbacks (relayed by an operator / integration) -----------

    suspend fun counterpartyAccepted(id: UUID): TransferRequest = inbound(id).also {
        orchestrator.signalCounterpartyAccepted(id)
    }

    suspend fun counterpartyRejected(id: UUID, reason: String): TransferRequest = inbound(id).also {
        orchestrator.signalCounterpartyRejected(id, reason)
    }

    suspend fun fundsReceived(id: UUID, arrival: FundsArrival): TransferRequest {
        val transfer = inbound(id)
        require(arrival.currency == transfer.currency) { "transferred currency must be ${transfer.currency}" }
        orchestrator.signalFundsReceived(id, arrival)
        return transfer
    }

    private suspend fun inbound(id: UUID): TransferRequest {
        val transfer = get(id, null)
        check(transfer.direction == TransferDirection.IN) { "transfer $id is not a transfer-in" }
        check(!transfer.status.terminal) { "transfer $id is already ${transfer.status}" }
        return transfer
    }

    // --- transfer-in: workflow callbacks ----------------------------------------------------------

    /** Sends the request to the ceding provider. A refusal ends the transfer with compensation. */
    suspend fun dispatchIn(id: UUID): DispatchResult {
        val transfer = get(id, null)
        if (transfer.status != TransferStatus.REQUESTED) {
            return if (transfer.status.terminal) DispatchResult.ENDED else DispatchResult.SENT
        }
        val receipt = counterparties.requestTransferIn(transfer)
        if (receipt.outcome == CounterpartyDispatch.REFUSED) {
            failIn(id, TransferStatus.FAILED, receipt.reason ?: "the ceding provider refused the request")
            return DispatchResult.ENDED
        }
        persist(
            transfer.sent(
                checkNotNull(receipt.reference) {
                    "a dispatched request carries a reference"
                },
                now(),
            ),
        )
        return DispatchResult.SENT
    }

    suspend fun recordAccepted(id: UUID) {
        val transfer = get(id, null)
        if (transfer.status == TransferStatus.SENT) persist(transfer.accepted(now()))
    }

    /**
     * Funds arrived: they buy units, the contract activates with the ORIGINAL start date carried
     * over (ADR-0334 §4 step 3), and the onboarding application completes.
     */
    suspend fun completeIn(id: UUID, arrival: FundsArrival) {
        val transfer = get(id, null)
        if (transfer.status == TransferStatus.COMPLETED) return
        check(!transfer.status.terminal) { "transfer $id already ended ${transfer.status}" }
        val contract = contracts.findById(transfer.contractId)
            ?: throw OnboardingNotFoundException("contract", transfer.contractId)
        val pack = packs.pinned(contract.jurisdiction, contract.productLine, contract.packVersion)
        val received = if (transfer.status == TransferStatus.FUNDS_RECEIVED) {
            transfer
        } else {
            persist(transfer.fundsReceived(arrival, pack.transfer.carriesIncentiveHistory, now()))
        }
        funds.subscribe(contract.id, arrival.amount, arrival.currency, "transfer-in:$id")
        // Booked in S3's contribution ledger as TRANSFER_IN (tax year reports it apart; no second order).
        transferInBooking.book(contract.id, id, arrival.amount, arrival.currency, today())
        tx.inTransaction {
            val current = contracts.findById(contract.id) ?: throw OnboardingNotFoundException("contract", contract.id)
            if (current.status == ContractStatus.PENDING_ACTIVATION) {
                contracts.save(current.activate(arrival.originalStartDate, now()))
            }
            val application = applications.findByTransferRequest(id)
            if (application != null && application.status == OnboardingStatus.SIGNED) {
                applications.save(application.activate(today(), now()))
            }
            persist(received.completed(emptyList(), now()))
        }
    }

    /**
     * Ends a transfer-in that will not complete, and compensates: an outstanding request is
     * withdrawn at the ceding provider, and the never-funded contract is closed.
     */
    suspend fun failIn(id: UUID, outcome: TransferStatus, reason: String) {
        val transfer = get(id, null)
        if (transfer.status.terminal) return
        val outstanding = transfer.status == TransferStatus.SENT || transfer.status == TransferStatus.ACCEPTED
        if (outstanding && outcome != TransferStatus.REJECTED) counterparties.cancelTransferIn(transfer)
        val compensation = if (outstanding && outcome != TransferStatus.REJECTED) {
            Compensation.CEDING_CANCELLED_AND_CONTRACT_CLOSED
        } else {
            Compensation.CONTRACT_CLOSED
        }
        tx.inTransaction {
            onboarding.closeContract(transfer.contractId)
            applications.findByTransferRequest(transfer.id)?.let { application ->
                if (application.status ==
                    OnboardingStatus.SIGNED
                ) {
                    applications.save(application.transferFailed(reason, now()))
                }
            }
            persist(transfer.failed(outcome, reason, compensation, now()))
        }
    }

    // --- transfer-out: workflow callbacks ----------------------------------------------------------

    /** Re-validates and values the contract; answers false when the request was rejected. */
    suspend fun valuateOut(id: UUID): Boolean {
        val transfer = get(id, null)
        if (transfer.status != TransferStatus.REQUESTED) return !transfer.status.terminal
        val contract = contracts.findById(transfer.contractId)
            ?: throw OnboardingNotFoundException("contract", transfer.contractId)
        if (contract.status != ContractStatus.ACTIVE && contract.status != ContractStatus.SUSPENDED) {
            persist(
                transfer.failed(TransferStatus.REJECTED, "contract is ${contract.status}", Compensation.NONE, now()),
            )
            return false
        }
        val pack = packs.pinned(contract.jurisdiction, contract.productLine, contract.packVersion)
        val valuation = funds.valuation(contract.id, transfer.currency)
        check(valuation.currency == transfer.currency) {
            "valuation currency ${valuation.currency} != ${transfer.currency}"
        }
        val fee = TransferTerms.fee(pack.transfer, contract.startDate, valuation.amount, today())
        persist(transfer.valuated(valuation.amount, fee, now()))
        return true
    }

    /** Sells the units; the reference is kept so compensation can reverse exactly this redemption. */
    suspend fun redeemOut(id: UUID): String {
        val transfer = get(id, null)
        transfer.redemptionRef?.let { return it }
        check(transfer.status == TransferStatus.VALUATED) { "transfer $id is ${transfer.status}, not VALUATED" }
        val ref = funds.redeem(
            transfer.contractId,
            checkNotNull(transfer.grossAmount),
            transfer.currency,
            "transfer-out:$id",
        ).reference
        persist(transfer.copy(redemptionRef = ref, updatedAt = now()))
        return ref
    }

    /** Pays the receiving provider, then closes the contract as TRANSFERRED_OUT. */
    suspend fun settleOut(id: UUID) {
        val transfer = get(id, null)
        if (transfer.status == TransferStatus.COMPLETED) return
        val history = transfers.findByContract(transfer.contractId)
            .filter { it.direction == TransferDirection.IN && it.status == TransferStatus.COMPLETED }
            .flatMap { it.incentiveHistory }
        val settled = if (transfer.status == TransferStatus.SETTLED) {
            transfer
        } else {
            // Pay only a valuated transfer that compensation has not reserved. A late settle
            // after compensation, or after the status left VALUATED, must not call the counterparty.
            if (transfer.status != TransferStatus.VALUATED || transfer.compensationIntentAt != null) {
                throw TransferPaymentUnresolvedException(
                    "transfer $id is ${transfer.status} and is not payable",
                )
            }
            // A claim already stored means an earlier attempt may have paid. A later local
            // refusal must not clear that claim.
            val claimAlreadyStored = transfer.paymentIntentAt != null
            val claimed = claimPayment(transfer)
            val payment = payCounterparty(claimed, history, claimAlreadyStored)
            recordSettlement(claimed, payment)
        }
        tx.inTransaction {
            val contract = contracts.findById(settled.contractId)
                ?: throw OnboardingNotFoundException("contract", settled.contractId)
            if (contract.status == ContractStatus.ACTIVE || contract.status == ContractStatus.SUSPENDED) {
                contracts.save(contract.requestTermination(now()).markTransferredOut(now()))
            } else if (contract.status == ContractStatus.TERMINATING) {
                contracts.save(contract.markTransferredOut(now()))
            }
            persist(settled.completed(history, now()))
        }
    }

    /**
     * Records that this transfer is about to be paid. The write happens before the counterparty
     * call, so a later failure can tell "may have been paid" from "never sent".
     */
    private suspend fun claimPayment(transfer: TransferRequest): TransferRequest {
        if (transfer.compensationIntentAt != null || transfer.status != TransferStatus.VALUATED) {
            throw TransferPaymentUnresolvedException(
                "transfer ${transfer.id} is reserved for compensation and is not payable",
            )
        }
        if (transfer.paymentIntentAt != null) return transfer
        return try {
            persist(transfer.copy(paymentIntentAt = now(), updatedAt = now()))
        } catch (conflict: ConcurrentModificationException) {
            val current = get(transfer.id, null)
            // Another settlement stored the claim first. The payment stays keyed by the transfer id.
            if (
                current.paymentIntentAt != null &&
                current.compensationIntentAt == null &&
                current.status == TransferStatus.VALUATED
            ) {
                return current
            }
            throw TransferPaymentUnresolvedException(
                "transfer ${transfer.id} changed before the payment claim",
                conflict,
            )
        }
    }

    // TooGenericExceptionCaught: any failure other than a first-attempt local refusal leaves the
    // outcome unknown. The claim is already stored, so the retry repeats the payment for this transfer.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun payCounterparty(
        transfer: TransferRequest,
        history: List<IncentiveHistoryEntry>,
        claimAlreadyStored: Boolean,
    ): String = try {
        val payment = counterparties.payTransferOut(transfer, history)
        if (payment.isBlank()) {
            throw TransferPaymentUnresolvedException("transfer ${transfer.id} payment carried no reference")
        }
        payment
    } catch (e: TransferPaymentUnresolvedException) {
        throw e
    } catch (e: IntegrationUnavailableException) {
        // The only counterparty adapter raises this before any request leaves the process.
        // Clear the claim only when this attempt created it. A claim stored by an earlier
        // attempt stays: that attempt may already have paid.
        if (claimAlreadyStored) {
            throw TransferPaymentUnresolvedException("transfer ${transfer.id} payment outcome is unknown", e)
        }
        releaseUnsentClaim(transfer, e)
        throw e
    } catch (e: Exception) {
        throw TransferPaymentUnresolvedException("transfer ${transfer.id} payment outcome is unknown", e)
    }

    // TooGenericExceptionCaught: if the claim cannot be cleared, compensation must keep treating
    // the payment as possibly sent.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun releaseUnsentClaim(transfer: TransferRequest, refusal: IntegrationUnavailableException) {
        try {
            persist(transfer.copy(paymentIntentAt = null, updatedAt = now()))
        } catch (clearFailed: Exception) {
            throw TransferPaymentUnresolvedException(
                "transfer ${transfer.id} payment did not leave and the claim could not be cleared",
                clearFailed,
            ).apply { addSuppressed(refusal) }
        }
    }

    // TooGenericExceptionCaught: a failed write after the payment, including a version conflict
    // (an IllegalStateException the workflow would not retry), must be retried, not compensated.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun recordSettlement(transfer: TransferRequest, payment: String): TransferRequest = try {
        persist(transfer.settled(checkNotNull(transfer.redemptionRef) { "redeem before settling" }, now()))
    } catch (e: Exception) {
        throw TransferPaymentUnresolvedException(
            "transfer ${transfer.id} was paid ($payment) and the settlement write failed",
            e,
        )
    }

    /** Compensation for a transfer-out that failed before paying out: the redemption is reversed. */
    suspend fun compensateOut(id: UUID, reason: String) {
        val transfer = reserveCompensation(id) ?: return
        if (closedCompensation(transfer)) return
        val ref = transfer.redemptionRef
        if (ref != null) {
            funds.reverseRedemption(
                transfer.contractId,
                Redemption(ref, checkNotNull(transfer.grossAmount)),
                transfer.currency,
            )
        }
        val compensation = if (ref != null) Compensation.REDEMPTION_REVERSED else Compensation.NONE
        val failed = if (transfer.status == TransferStatus.REQUESTED) TransferStatus.REJECTED else TransferStatus.FAILED
        persist(transfer.failed(failed, reason, compensation, now()))
    }

    /**
     * Reserves the row for compensation before any redemption reverse. The reservation is a
     * versioned write, so a payment claim that landed after the unlocked read wins and the
     * reverse does not run. Returns null when the transfer is already settled or terminal.
     */
    private suspend fun reserveCompensation(id: UUID): TransferRequest? {
        alreadyReserved(get(id, null))?.let { return it }
        val transfer = get(id, null)
        if (closedCompensation(transfer)) return null
        refusePaidCompensation(transfer)
        return try {
            persist(transfer.copy(compensationIntentAt = now(), updatedAt = now()))
        } catch (conflict: ConcurrentModificationException) {
            val current = get(id, null)
            if (closedCompensation(current)) return null
            refusePaidCompensation(current)
            if (current.compensationIntentAt != null) return current
            throw conflict
        }
    }

    /** An earlier compensation reservation can be resumed. A closed transfer is left untouched. */
    private fun alreadyReserved(transfer: TransferRequest): TransferRequest? {
        if (closedCompensation(transfer)) return null
        refusePaidCompensation(transfer)
        return transfer.takeIf { it.compensationIntentAt != null }
    }

    private fun refusePaidCompensation(transfer: TransferRequest) {
        // The claim is written before the counterparty call. Its presence means the payment may
        // have left, so the redemption stays and the caller retries settlement.
        if (transfer.paymentIntentAt != null) {
            throw TransferPaymentUnresolvedException(
                "transfer ${transfer.id} may already have been paid; the redemption is not reversed",
            )
        }
    }

    private fun closedCompensation(transfer: TransferRequest): Boolean =
        transfer.status.terminal || transfer.status == TransferStatus.SETTLED
}
