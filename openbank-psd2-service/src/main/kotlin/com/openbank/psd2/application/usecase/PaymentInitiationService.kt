// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.psd2.application.port.`in`.GetPaymentStatusQuery
import com.openbank.psd2.application.port.`in`.InitiatePaymentCommand
import com.openbank.psd2.application.port.`in`.PaymentAuthorisationQuery
import com.openbank.psd2.application.port.`in`.PaymentInitiationUseCase
import com.openbank.psd2.application.port.`in`.ScaStatusOb
import com.openbank.psd2.application.port.out.ClaimedInitiation
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.PaymentInitiationStore
import com.openbank.psd2.application.port.out.PaymentRails
import com.openbank.psd2.application.port.out.PsuApprovalClient
import com.openbank.psd2.application.port.out.PsuDecision
import com.openbank.psd2.application.port.out.RailAnswer
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.InitiationState
import com.openbank.psd2.domain.model.ObLinks
import com.openbank.psd2.domain.model.PaymentInitiationResponse
import com.openbank.psd2.domain.model.PaymentInstruction
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * A payment that a third party initiates (#15016). It is recorded first, then the PSU approves exactly
 * that record on their own device, and only then does it go to the payment rail. Every step is repeatable:
 * the approval can be spent once, and the rail knows the payment by a key derived from its id.
 */
@ApplicationScoped
class PaymentInitiationService(
    private val store: PaymentInitiationStore,
    private val payers: PayerResolver,
    private val consents: ConsentServiceClient,
    private val approvals: PsuApprovalClient,
    private val rails: PaymentRails,
    private val clock: Clock,
    private val switch: PaymentInitiationSwitch,
) : PaymentInitiationUseCase {

    override suspend fun initiatePayment(command: InitiatePaymentCommand): PaymentInitiationResponse {
        switch.requireOn(command.product)
        val instruction = PaymentInstructions.of(command.product, command.payment, clock)
        if (command.idempotencyKey.length > MAX_REQUEST_ID) {
            throw Psd2RequestFormatException("The request id is too long")
        }
        consents.requireIfNamed(command, instruction.debtorIban)
        val initiation = store.findByRequest(command.tppId, command.product, command.idempotencyKey)
            ?: store.addOrGet(newInitiation(command, instruction))
            ?: throw ApprovalRequestsExceededException()
        if (initiation.instruction != instruction || initiation.consentId != command.consentId) {
            throw PaymentRequestReusedException()
        }
        val challengeId = initiation.challengeId
            ?: store.attachChallenge(initiation.id, approvals.requestPaymentApproval(initiation))

        val self = "/v1/payments/${command.product.name.lowercase().replace('_', '-')}/${initiation.id}"
        return PaymentInitiationResponse(
            paymentId = initiation.id.toString(),
            // A repeated request meets the payment as it is now; settlement is read from the status only.
            transactionStatus = when (initiation.state) {
                InitiationState.AWAITING_PSU -> PaymentStatus.RCVD
                InitiationState.APPROVED, InitiationState.SUBMITTED -> PaymentStatus.PDNG
                InitiationState.REJECTED -> PaymentStatus.RJCT
            },
            scaStatus = scaStatusOf(initiation.state).wire,
            links = ObLinks(self = self, status = "$self/status", scaStatus = "$self/authorisations/$challengeId"),
        )
    }

    override suspend fun getPaymentStatus(query: GetPaymentStatusQuery): PaymentStatus {
        val initiation = advanced(requireOwn(query.paymentId, query.tppId, query.product))
        return when (initiation.state) {
            InitiationState.AWAITING_PSU -> PaymentStatus.RCVD
            InitiationState.APPROVED -> PaymentStatus.PDNG
            InitiationState.REJECTED -> PaymentStatus.RJCT
            InitiationState.SUBMITTED ->
                rails.status(initiation.product, checkNotNull(initiation.railPaymentId) { "submitted without an id" })
        }
    }

    override suspend fun getAuthorisation(query: PaymentAuthorisationQuery): ScaStatusOb {
        val initiation = requireOwn(query.paymentId, query.tppId, query.product)
        if (initiation.challengeId?.toString() != query.authorisationId) throw AuthorisationNotFoundException()
        return scaStatusOf(advanced(initiation).state)
    }

    override suspend fun advance(paymentId: UUID) {
        store.find(paymentId)?.let { advanced(it) }
    }

    /** Moves the payment on as far as the PSU and the rail allow now. Only one caller at a time does so. */
    private suspend fun advanced(initiation: Initiation): Initiation {
        if (initiation.state == InitiationState.SUBMITTED || initiation.state == InitiationState.REJECTED) {
            return initiation
        }
        val claim = store.claim(initiation.id) ?: return store.find(initiation.id) ?: initiation
        try {
            when (claim.initiation.state) {
                InitiationState.AWAITING_PSU ->
                    if (switch.isOn(initiation.product) && approvedNow(claim)) submit(claim, nothingSent = true)
                InitiationState.APPROVED -> resume(claim)
                InitiationState.SUBMITTED, InitiationState.REJECTED -> Unit
            }
        } finally {
            withContext(NonCancellable) { store.release(claim) }
        }
        return checkNotNull(store.find(initiation.id)) { "initiation disappeared" }
    }

    private suspend fun approvedNow(claim: ClaimedInitiation): Boolean {
        val challengeId = claim.initiation.challengeId ?: return false
        // Asked before the approval is spent: nothing has been sent yet, so refusing here is final and safe.
        if (!payers.canStillPay(claim.initiation)) {
            store.advance(claim, InitiationState.REJECTED)
            return false
        }
        when (approvals.spendPaymentApproval(challengeId, claim.initiation)) {
            PsuDecision.APPROVED -> {
                store.advance(claim, InitiationState.APPROVED)
                return true
            }
            PsuDecision.PENDING -> Unit
            // NOT_SPENDABLE: spent earlier without that being recorded here. Nothing was sent then, because
            // sending follows the record, so rejecting is safe and the TPP can start again.
            PsuDecision.NOT_SPENDABLE, PsuDecision.REFUSED, PsuDecision.EXPIRED ->
                store.advance(claim, InitiationState.REJECTED)
        }
        return false
    }

    /**
     * An earlier attempt may have paid, so its result is settled before anything else is decided. An order
     * is sent only while the approval is recent: the PSU approved a payment for that day, not for later.
     */
    private suspend fun resume(claim: ClaimedInitiation) {
        val initiation = claim.initiation
        val nothingSent = initiation.sentAt?.isBefore(clock.instant() - ATTEMPT_IS_OVER) ?: true
        val recent = initiation.approvedAt?.isAfter(clock.instant() - APPROVAL_IS_RECENT) ?: false
        val earlier = initiation.sentAt?.let { rails.find(initiation) }
        when {
            earlier != null -> store.advance(claim, InitiationState.SUBMITTED, earlier)
            recent && !switch.isOn(initiation.product) -> Unit
            recent && payers.canStillPay(initiation) -> submit(claim, nothingSent)
            nothingSent -> store.advance(claim, InitiationState.REJECTED)
        }
    }

    /** [nothingSent]: no earlier attempt exists or can still arrive, so a refusal is the final word. */
    private suspend fun submit(claim: ClaimedInitiation, nothingSent: Boolean) {
        store.sending(claim)
        when (val answer = rails.submit(claim.initiation)) {
            is RailAnswer.Accepted -> store.advance(claim, InitiationState.SUBMITTED, answer.paymentId)
            // A refusal is final only when the payment service also holds no payment, and none can still arrive.
            RailAnswer.Refused -> {
                val existing = rails.find(claim.initiation)
                when {
                    existing != null -> store.advance(claim, InitiationState.SUBMITTED, existing)
                    nothingSent -> store.advance(claim, InitiationState.REJECTED)
                    else -> throw UpstreamUnavailableException("payment rail")
                }
            }
        }
    }

    private suspend fun newInitiation(command: InitiatePaymentCommand, instruction: PaymentInstruction): Initiation {
        // One answer for every reason, so that a third party cannot use payments to look accounts up.
        val payer = payers.payerOf(instruction.debtorIban)
            ?: throw Psd2RequestFormatException("The debtor account cannot be used")
        return Initiation(
            id = Ids.newId(),
            tppId = command.tppId,
            product = command.product,
            requestId = command.idempotencyKey,
            instruction = instruction,
            payer = payer,
            consentId = command.consentId,
        )
    }

    /** Another TPP's payment, and one asked for under the wrong product, are both simply unknown. */
    private suspend fun requireOwn(paymentId: String, tppId: String, product: PaymentProduct): Initiation =
        runCatching { UUID.fromString(paymentId) }.getOrNull()
            ?.let { store.find(it) }
            ?.takeIf { it.tppId == tppId && it.product == product }
            ?: throw PaymentNotFoundException(paymentId)

    private companion object {
        const val MAX_REQUEST_ID = 128

        /** Far longer than any request to a payment service, or its idempotency reservation, can live. */
        val ATTEMPT_IS_OVER: Duration = Duration.ofMinutes(10)

        /** After this an approved payment is no longer sent, only looked up. */
        val APPROVAL_IS_RECENT: Duration = Duration.ofHours(1)
    }
}

private suspend fun PayerResolver.canStillPay(initiation: Initiation): Boolean =
    stillPays(initiation.payer, initiation.instruction.debtorIban)

/** Berlin Group makes Consent-ID optional here: the PSU approves this very payment. */
private suspend fun ConsentServiceClient.requireIfNamed(command: InitiatePaymentCommand, debtorIban: String) {
    val consentId = command.consentId ?: return
    val domestic = command.product == PaymentProduct.DOMESTIC_CZ
    val scope = if (domestic) "DOMESTIC_PAYMENT_INITIATE" else "PAYMENTS_INITIATE"
    if (!validateConsent(consentId, command.tppId, scope, debtorIban)) {
        throw ConsentUnauthorizedException("Consent does not allow payment initiation")
    }
}

private fun scaStatusOf(state: InitiationState) = when (state) {
    InitiationState.AWAITING_PSU -> ScaStatusOb.STARTED
    InitiationState.REJECTED -> ScaStatusOb.FAILED
    InitiationState.APPROVED, InitiationState.SUBMITTED -> ScaStatusOb.FINALISED
}
