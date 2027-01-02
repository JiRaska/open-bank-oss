// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.persistence.mapper

import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.domain.model.HoldDecision
import com.openbank.domestic.domain.model.InitiationChannel
import com.openbank.domestic.domain.model.InitiationOrigin
import com.openbank.domestic.domain.model.PaymentInitiator
import com.openbank.domestic.domain.model.RecordedFraudScore
import com.openbank.domestic.infrastructure.persistence.entity.DomesticPaymentEntity
import com.openbank.libs.domain.error.DomainException
import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.PlatformErrorCode
import com.openbank.libs.domain.money.Money
import java.util.UUID

fun DomesticPayment.toEntity() = DomesticPaymentEntity().also {
    it.paymentId = id
    it.idempotencyKey = idempotencyKey
    it.status = status.name
    it.debtorAccountId = debtorAccountId
    it.debtorAccountNumber = debtorAccountNumber
    it.debtorBankCode = debtorBankCode
    it.debtorName = debtorName
    it.creditorAccountNumber = creditorAccountNumber
    it.creditorBankCode = creditorBankCode
    it.creditorName = creditorName
    it.amount = amount.amount
    it.currency = currency
    it.variableSymbol = variableSymbol
    it.specificSymbol = specificSymbol
    it.constantSymbol = constantSymbol
    it.messageForPayee = messageForPayee
    it.priority = priority.name
    it.transferScope = transferScope.name
    it.technicalAccountCode = technicalAccountCode
    it.statementLabel = statementLabel
    it.endToEndId = endToEndId
    it.rejectReason = rejectReason?.name
    it.rejectDetail = rejectDetail
    it.submittedAt = submittedAt
    it.schemeDispatchedAt = schemeDispatchedAt
    it.settledAt = settledAt
    it.createdAt = createdAt
    it.updatedAt = updatedAt
    it.initiatedByPartyId = initiatedByPartyId
    it.initiatedByPsd2 = initiatedByPsd2
    it.initiatedByAccount = initiator?.account
    it.initiatorPersonId = initiator?.personId
    it.requestFingerprint = requestFingerprint
    it.customerSubmissionScope = customerSubmissionScope
    it.originalSubmissionKeyDigest = originalSubmissionKeyDigest
    it.originChannel = initiationOrigin?.channel?.name
    it.originProposalId = initiationOrigin?.proposalId
    it.originMcpClientId = initiationOrigin?.mcpClientId
    it.originMandateId = initiationOrigin?.mandateId
    it.originMandateRevision = initiationOrigin?.mandateRevision
    it.delegationId = delegationId
    it.reservationId = reservationId
    it.aggregateRevision = aggregateRevision
    it.admissionRequired = admissionRequired
    it.admittedAt = admittedAt
    it.heldAt = heldAt
    it.holdCaseRequestedAt = holdCaseRequestedAt
    it.holdDecision = holdDecision?.name
    it.holdReview = holdReview
    it.holdCaseReasons = holdCaseReasons.toColumn()
    it.admissionFraudVerdict = admissionFraudScore?.verdict
    it.admissionFraudScore = admissionFraudScore?.score
    it.admissionFraudRuleVersion = admissionFraudScore?.ruleVersion
}

/**
 * A stored payment row holds a value this service cannot read, for example a reject reason written
 * to the database by hand. The data is at fault, not the caller (#20422), so libs-runtime's shared
 * mapper answers 500 and not the 400 of a plain [IllegalArgumentException]. The caller gets a fixed
 * text; the payment id and the stored value go to the log only.
 */
class UnreadableDomesticPaymentException(paymentId: UUID, cause: IllegalArgumentException) :
    DomainException(
        ErrorCategory.INTERNAL,
        PlatformErrorCode.INTERNAL_ERROR,
        clientMessage = "A stored payment cannot be read",
        internalDetail = "Stored domestic payment $paymentId cannot be read: ${cause.message}",
        cause = cause,
    )

fun DomesticPaymentEntity.toDomain(): DomesticPayment = try {
    readDomain()
} catch (ex: IllegalArgumentException) {
    throw UnreadableDomesticPaymentException(paymentId, ex)
}

private fun DomesticPaymentEntity.readDomain() = DomesticPayment(
    id = paymentId,
    idempotencyKey = idempotencyKey,
    status = DomesticPaymentStatus.valueOf(status),
    debtorAccountId = debtorAccountId,
    debtorAccountNumber = debtorAccountNumber,
    debtorBankCode = debtorBankCode,
    debtorName = debtorName,
    creditorAccountNumber = creditorAccountNumber,
    creditorBankCode = creditorBankCode,
    creditorName = creditorName,
    // NUMERIC(20,6) column, kernel Money in the domain (#11604): a stored value always has at most
    // the currency's minor-unit digits (every write came through the inbound Money boundary), so
    // this is an exact rescale — 100.500000 CZK reads back as 100.50 CZK, numerically equal.
    amount = Money.of(amount, currency),
    variableSymbol = variableSymbol,
    specificSymbol = specificSymbol,
    constantSymbol = constantSymbol,
    messageForPayee = messageForPayee,
    priority = DomesticPaymentPriority.valueOf(priority),
    transferScope = DomesticTransferScope.valueOf(transferScope),
    technicalAccountCode = technicalAccountCode,
    statementLabel = statementLabel,
    endToEndId = endToEndId,
    rejectReason = rejectReason?.let(DomesticRejectReason::valueOf),
    rejectDetail = rejectDetail,
    submittedAt = submittedAt,
    settledAt = settledAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
    schemeDispatchedAt = schemeDispatchedAt,
    initiatedByPartyId = initiatedByPartyId,
    initiatedByPsd2 = initiatedByPsd2,
    initiator = initiatedByAccount?.let { PaymentInitiator(it, initiatorPersonId) },
    requestFingerprint = requestFingerprint,
    customerSubmissionScope = customerSubmissionScope,
    originalSubmissionKeyDigest = originalSubmissionKeyDigest,
    initiationOrigin = originChannel?.let {
        InitiationOrigin(
            channel = InitiationChannel.valueOf(it),
            proposalId = requireNotNull(originProposalId),
            mcpClientId = requireNotNull(originMcpClientId),
            mandateId = originMandateId,
            mandateRevision = originMandateRevision,
        )
    },
    delegationId = delegationId,
    reservationId = reservationId,
    aggregateRevision = aggregateRevision,
    admissionRequired = admissionRequired == true,
    admittedAt = admittedAt,
    heldAt = heldAt,
    holdCaseRequestedAt = holdCaseRequestedAt,
    holdDecision = holdDecision?.let(HoldDecision::valueOf),
    holdReview = holdReview ?: 1,
    holdCaseReasons = holdCaseReasons.toReasons(),
    admissionFraudScore = admissionFraudVerdict?.let { verdict ->
        RecordedFraudScore(verdict, admissionFraudScore ?: 0, admissionFraudRuleVersion.orEmpty())
    },
)

/** The covered reasons of a hold's case as one column: sorted, comma-separated; null when there are none. */
fun Set<String>.toColumn(): String? = sorted().joinToString(",").ifEmpty { null }

fun String?.toReasons(): Set<String> = this?.split(",")?.filter { it.isNotBlank() }?.toSet().orEmpty()
