// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest.dto

import com.fasterxml.jackson.databind.annotation.JsonSerialize
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer
import com.openbank.domestic.application.port.`in`.CreateDomesticPaymentCommand
import com.openbank.domestic.application.port.`in`.TransitionDomesticPaymentStatusCommand
import com.openbank.domestic.application.usecase.CzechDomesticIban
import com.openbank.domestic.domain.error.DomesticSchemeRules
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.domain.model.InitiationChannel
import com.openbank.domestic.domain.model.InitiationOrigin
import com.openbank.libs.domain.error.requireValid
import com.openbank.libs.domain.money.Money
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class CreateDomesticPaymentRequest(
    val debtorAccountId: UUID,
    val debtorAccountNumber: String,
    val debtorBankCode: String,
    val debtorName: String,
    val creditorAccountNumber: String,
    val creditorBankCode: String,
    val creditorName: String,
    val amount: BigDecimal?,
    val currency: String?,
    val variableSymbol: String?,
    val specificSymbol: String?,
    val constantSymbol: String?,
    val messageForPayee: String?,
    val priority: String,
    val transferScope: String? = null,
    val technicalAccountCode: String? = null,
    val statementLabel: String?,
    val endToEndId: String?,
    val customerSubmissionScope: String? = null,
    /** ADR-0400 D7: accepted only from the verified customer-edge workload. */
    val initiationOrigin: InitiationOriginRequest? = null,
) {
    fun toCommand(
        idempotencyKey: String,
        actorId: UUID? = null,
        actorScope: String? = null,
        synthetic: Boolean = false,
    ): CreateDomesticPaymentCommand = CreateDomesticPaymentCommand(
        idempotencyKey = idempotencyKey,
        debtorAccountId = debtorAccountId,
        debtorAccountNumber = czechAccount(debtorAccountNumber, debtorBankCode, "debtorAccountNumber"),
        debtorBankCode = debtorBankCode,
        debtorName = debtorName,
        creditorAccountNumber = czechAccount(creditorAccountNumber, creditorBankCode, "creditorAccountNumber"),
        creditorBankCode = creditorBankCode,
        creditorName = creditorName,
        // #11604: build kernel Money here, before the use case looks up or binds the Idempotency-Key.
        // An over-scale amount, an unsupported currency or an absent/out-of-range amount is an
        // InvalidMoneyException (400 via libs-runtime's InvalidMoneyExceptionMapper); a zero or
        // negative amount is a ValidationFailure (400 VALIDATION_ERROR). Nothing is persisted.
        amount = inboundAmount(amount, currency),
        variableSymbol = variableSymbol,
        specificSymbol = specificSymbol,
        constantSymbol = constantSymbol,
        messageForPayee = messageForPayee,
        priority = DomesticPaymentPriority.valueOf(priority),
        technicalAccountCode = technicalAccountCode,
        statementLabel = statementLabel,
        endToEndId = endToEndId,
        actorId = actorId,
        actorScope = actorScope,
        synthetic = synthetic,
    )
}

/**
 * #16000 part 3 — a payment the verified customer-edge creates for a delegate, bound to the spend
 * reservation delegation-service already holds for it.
 *
 * [reservationId] selects the projection row; [delegationId] and [actingPartyId] are what the edge
 * believes and are CHECKED against that row, never trusted in place of it. The debtor account,
 * amount and currency are checked against the reservation too (amount and currency in the
 * repository, under the binding row lock). There is no `customerSubmissionScope`: the delegate's
 * replay binding is the reservation itself.
 */
data class CreateDelegatedDomesticPaymentRequest(
    val reservationId: UUID?,
    val delegationId: UUID?,
    val actingPartyId: UUID?,
    val debtorAccountId: UUID?,
    val debtorAccountNumber: String?,
    val debtorBankCode: String?,
    val debtorName: String?,
    val creditorAccountNumber: String?,
    val creditorBankCode: String?,
    val creditorName: String?,
    val amount: BigDecimal?,
    val currency: String?,
    val variableSymbol: String? = null,
    val specificSymbol: String? = null,
    val constantSymbol: String? = null,
    val messageForPayee: String? = null,
    val priority: String? = null,
    val statementLabel: String? = null,
    val endToEndId: String? = null,
    /**
     * ADR-0400 D7: an MCP-approved payment a delegate makes reaches the rail through THIS route
     * (the edge's reservation-bound create), so the origin must be carried here as well, never
     * dropped. The whole endpoint is already restricted to the verified customer-edge workload.
     */
    val initiationOrigin: InitiationOriginRequest? = null,
) {
    fun toCommand(idempotencyKey: String, synthetic: Boolean): CreateDomesticPaymentCommand =
        CreateDomesticPaymentCommand(
            idempotencyKey = idempotencyKey,
            debtorAccountId = requireNotNull(debtorAccountId) { "debtorAccountId is required" },
            debtorAccountNumber = czechAccount(
                requireNotNull(debtorAccountNumber) { "debtorAccountNumber is required" },
                requireNotNull(debtorBankCode) { "debtorBankCode is required" },
                "debtorAccountNumber",
            ),
            debtorBankCode = requireNotNull(debtorBankCode) { "debtorBankCode is required" },
            debtorName = requireNotNull(debtorName) { "debtorName is required" },
            creditorAccountNumber = czechAccount(
                requireNotNull(creditorAccountNumber) { "creditorAccountNumber is required" },
                requireNotNull(creditorBankCode) { "creditorBankCode is required" },
                "creditorAccountNumber",
            ),
            creditorBankCode = requireNotNull(creditorBankCode) { "creditorBankCode is required" },
            creditorName = requireNotNull(creditorName) { "creditorName is required" },
            amount = inboundAmount(amount, currency),
            variableSymbol = variableSymbol,
            specificSymbol = specificSymbol,
            constantSymbol = constantSymbol,
            messageForPayee = messageForPayee,
            priority = DomesticPaymentPriority.valueOf(priority ?: DomesticPaymentPriority.STANDARD.name),
            statementLabel = statementLabel,
            endToEndId = endToEndId,
            synthetic = synthetic,
            initiationOrigin = initiationOrigin?.toDomain(),
        )
}

/**
 * #16748: presence and length are not validity. The account number must be one a Czech bank could
 * issue (ČNB mod-11 on prefix and base; the bank code is checked for four-digit shape only — there
 * is no registry of assigned codes here), or it is a 400 here — before any Idempotency-Key is bound
 * and long before the scheme adapter would have to build an IBAN for it.
 */
internal fun czechAccount(accountNumber: String, bankCode: String, field: String): String {
    requireValid(CzechDomesticIban.fromAccountNumber(accountNumber, bankCode) != null, field) {
        "$field is not a valid Czech account number for bank code $bankCode"
    }
    return accountNumber
}

/** A domestic payment moves a strictly positive amount; Money itself admits zero and negatives. */
internal fun inboundAmount(amount: BigDecimal?, currency: String?): Money {
    val parsed = Money.parseInbound(amount, currency)
    requireValid(parsed.isPositive(), "amount") { "amount must be greater than zero" }
    return DomesticSchemeRules.requireSchemeCurrency(parsed)
}

data class DomesticPaymentSubmissionLookup(
    val debtorAccountId: UUID?,
    val customerSubmissionScope: String?,
    val originalSubmissionKeyDigest: String? = null,
)

data class TransitionDomesticPaymentStatusRequest(
    val targetStatus: String,
    val rejectReason: String? = null,
    val rejectDetail: String? = null,
) {
    fun toCommand(paymentId: UUID, consumedApprovalId: UUID? = null) = TransitionDomesticPaymentStatusCommand(
        paymentId = paymentId,
        targetStatus = DomesticPaymentStatus.valueOf(targetStatus),
        rejectReason = rejectReason?.let(DomesticRejectReason::valueOf),
        rejectDetail = rejectDetail,
        consumedApprovalId = consumedApprovalId,
    )
}

data class DomesticPaymentResponse(
    val id: UUID,
    val idempotencyKey: String,
    val status: DomesticPaymentStatus,
    val debtorAccountId: UUID,
    val debtorAccountNumber: String,
    val debtorBankCode: String,
    val debtorName: String,
    val creditorAccountNumber: String,
    val creditorBankCode: String,
    val creditorName: String,
    @JsonSerialize(using = ToStringSerializer::class)
    val amount: BigDecimal,
    val currency: String,
    val variableSymbol: String?,
    val specificSymbol: String?,
    val constantSymbol: String?,
    val messageForPayee: String?,
    val priority: DomesticPaymentPriority,
    val transferScope: DomesticTransferScope,
    val technicalAccountCode: String?,
    val statementLabel: String?,
    val endToEndId: String,
    val rejectReason: DomesticRejectReason?,
    val rejectDetail: String?,
    val submittedAt: Instant?,
    val settledAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val aggregateRevision: Long,
)

fun DomesticPayment.toResponse() = DomesticPaymentResponse(
    id = id,
    idempotencyKey = idempotencyKey,
    status = status,
    debtorAccountId = debtorAccountId,
    debtorAccountNumber = debtorAccountNumber,
    debtorBankCode = debtorBankCode,
    debtorName = debtorName,
    creditorAccountNumber = creditorAccountNumber,
    creditorBankCode = creditorBankCode,
    creditorName = creditorName,
    amount = amount.amount,
    currency = currency,
    variableSymbol = variableSymbol,
    specificSymbol = specificSymbol,
    constantSymbol = constantSymbol,
    messageForPayee = messageForPayee,
    priority = priority,
    transferScope = transferScope,
    technicalAccountCode = technicalAccountCode,
    statementLabel = statementLabel,
    endToEndId = endToEndId,
    rejectReason = rejectReason,
    rejectDetail = rejectDetail,
    submittedAt = submittedAt,
    settledAt = settledAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
    aggregateRevision = aggregateRevision,
)

/** ADR-0400 D7 — wire form of the agent-origin reference; validated by [InitiationOrigin]. */
data class InitiationOriginRequest(
    val channel: String?,
    val proposalId: UUID?,
    val mcpClientId: String?,
    val mandateId: UUID? = null,
    val mandateRevision: Long? = null,
) {
    fun toDomain(): InitiationOrigin = InitiationOrigin(
        channel = requireNotNull(channel?.let { c -> InitiationChannel.entries.firstOrNull { it.name == c } }) {
            "initiationOrigin.channel must be one of ${InitiationChannel.entries}"
        },
        proposalId = requireNotNull(proposalId) { "initiationOrigin.proposalId is required" },
        mcpClientId = requireNotNull(mcpClientId) { "initiationOrigin.mcpClientId is required" },
        mandateId = mandateId,
        mandateRevision = mandateRevision,
    )
}
