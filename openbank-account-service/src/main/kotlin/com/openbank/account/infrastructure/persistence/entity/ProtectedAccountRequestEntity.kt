// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.entity

import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.EscalationReason
import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountEscalation
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.Rejection
import com.openbank.account.domain.model.protectedaccount.Withdrawal
import com.openbank.account.domain.model.protectedaccount.WithdrawalRequest
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@Entity
@Table(name = "protected_account_requests")
class ProtectedAccountRequestEntity {
    @Id
    @Column(name = "id")
    lateinit var id: UUID

    @Column(name = "party_id", nullable = false)
    lateinit var partyId: UUID

    @Column(name = "debtor_legal_name", nullable = false)
    lateinit var debtorLegalName: String

    @Column(name = "debtor_enforced_account_id")
    var debtorEnforcedAccountId: UUID? = null

    @Column(name = "declared_no_other_protected_account", nullable = false)
    var declaredNoOtherProtectedAccount: Boolean = false

    @Column(name = "requested_on", nullable = false)
    lateinit var requestedOn: LocalDate

    @Column(name = "due_by", nullable = false)
    lateinit var dueBy: LocalDate

    @Column(name = "operational_due_by", nullable = false)
    lateinit var operationalDueBy: LocalDate

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    lateinit var status: ProtectedAccountRequestStatus

    @Column(name = "court_notice_reference")
    var noticeReference: String? = null

    @Column(name = "court_notice_received_on")
    var noticeReceivedOn: LocalDate? = null

    @Column(name = "court_notice_payer_account")
    var noticePayerAccount: String? = null

    @Column(name = "court_notice_enforced_account")
    var noticeEnforcedAccount: String? = null

    @Column(name = "court_notice_recorded_by")
    var noticeRecordedBy: String? = null

    @Column(name = "court_notice_source_message_id")
    var noticeSourceMessageId: String? = null

    @Enumerated(EnumType.STRING)
    @Column(name = "court_notice_verification")
    var noticeVerification: NoticeVerification? = null

    @Column(name = "proposed_by")
    var proposedBy: String? = null

    @Column(name = "approved_by")
    var approvedBy: String? = null

    @Column(name = "court_notice_approval_evidence_version")
    var approvalEvidenceVersion: String? = null

    @Column(name = "rejected_by")
    var rejectedBy: String? = null

    @Column(name = "rejection_reason")
    var rejectionReason: String? = null

    @Column(name = "rejected_at")
    var rejectedAt: Instant? = null

    @Column(name = "withdrawal_requested_by")
    var withdrawalRequestedBy: String? = null

    @Column(name = "withdrawal_reason")
    var withdrawalReason: String? = null

    @Column(name = "withdrawal_document_ref")
    var withdrawalDocumentRef: String? = null

    @Column(name = "withdrawal_requested_at")
    var withdrawalRequestedAt: Instant? = null

    @Column(name = "withdrawal_confirmed_by")
    var withdrawalConfirmedBy: String? = null

    @Column(name = "withdrawn_at")
    var withdrawnAt: Instant? = null

    @Column(name = "opened_account_id")
    var openedAccountId: UUID? = null

    @Column(name = "account_id")
    var accountId: UUID? = null

    @Column(name = "established_on")
    var establishedOn: LocalDate? = null

    @Column(name = "duplicate_of_account_id")
    var duplicateOfAccountId: UUID? = null

    @Column(name = "duplicate_discovered_at")
    var duplicateDiscoveredAt: Instant? = null

    @Column(name = "courts_notify_by")
    var courtsNotifyBy: LocalDate? = null

    @Enumerated(EnumType.STRING)
    @Column(name = "escalation_reason")
    var escalationReason: EscalationReason? = null

    @Column(name = "escalated_at")
    var escalatedAt: Instant? = null

    @Column(name = "created_at", nullable = false)
    lateinit var createdAt: Instant

    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0

    fun toDomain(): ProtectedAccountRequest = ProtectedAccountRequest(
        id = id,
        partyId = partyId,
        debtorLegalName = debtorLegalName,
        enforcedAccountId = debtorEnforcedAccountId,
        declaredNoOtherProtectedAccount = declaredNoOtherProtectedAccount,
        requestedOn = requestedOn,
        dueBy = dueBy,
        operationalDueBy = operationalDueBy,
        status = status,
        courtNotice = noticeReference?.let {
            CourtNotice(
                reference = it,
                receivedOn = checkNotNull(noticeReceivedOn),
                payerAccount = checkNotNull(noticePayerAccount),
                enforcedAccount = checkNotNull(noticeEnforcedAccount),
                recordedBy = checkNotNull(noticeRecordedBy),
                sourceMessageId = checkNotNull(noticeSourceMessageId),
                verification = checkNotNull(noticeVerification),
            )
        },
        createdAt = createdAt,
        proposedBy = proposedBy,
        approvedBy = approvedBy,
        approvalEvidenceVersion = approvalEvidenceVersion,
        lastRejection = rejectedBy?.let { Rejection(it, checkNotNull(rejectionReason), checkNotNull(rejectedAt)) },
        pendingWithdrawal = withdrawalRequestedBy?.takeIf { withdrawalConfirmedBy == null }?.let {
            WithdrawalRequest(
                it,
                checkNotNull(withdrawalReason),
                checkNotNull(withdrawalDocumentRef),
                checkNotNull(withdrawalRequestedAt),
            )
        },
        withdrawal = withdrawalConfirmedBy?.let {
            Withdrawal(
                requestedBy = checkNotNull(withdrawalRequestedBy),
                confirmedBy = it,
                reason = checkNotNull(withdrawalReason),
                documentReference = checkNotNull(withdrawalDocumentRef),
                at = checkNotNull(withdrawnAt),
            )
        },
        openedAccountId = openedAccountId,
        accountId = accountId,
        establishedOn = establishedOn,
        duplicateOfAccountId = duplicateOfAccountId,
        duplicateDiscoveredAt = duplicateDiscoveredAt,
        courtsNotifyBy = courtsNotifyBy,
        escalation = escalationReason?.let { ProtectedAccountEscalation(it, checkNotNull(escalatedAt)) },
        version = version,
    )

    /** Copy every mutable fact of [d] onto this (possibly managed) entity; the version is untouched. */
    fun copyFrom(d: ProtectedAccountRequest): ProtectedAccountRequestEntity = apply {
        operationalDueBy = d.operationalDueBy
        status = d.status
        noticeReference = d.courtNotice?.reference
        noticeReceivedOn = d.courtNotice?.receivedOn
        noticePayerAccount = d.courtNotice?.payerAccount
        noticeEnforcedAccount = d.courtNotice?.enforcedAccount
        noticeRecordedBy = d.courtNotice?.recordedBy
        noticeSourceMessageId = d.courtNotice?.sourceMessageId
        noticeVerification = d.courtNotice?.verification
        proposedBy = d.proposedBy
        approvedBy = d.approvedBy
        approvalEvidenceVersion = d.approvalEvidenceVersion
        rejectedBy = d.lastRejection?.by
        rejectionReason = d.lastRejection?.reason
        rejectedAt = d.lastRejection?.at
        val w = d.withdrawal
        val pw = d.pendingWithdrawal
        withdrawalRequestedBy = w?.requestedBy ?: pw?.by
        withdrawalReason = w?.reason ?: pw?.reason
        withdrawalDocumentRef = w?.documentReference ?: pw?.documentReference
        withdrawalRequestedAt = pw?.at ?: w?.let { withdrawalRequestedAt ?: it.at }
        withdrawalConfirmedBy = w?.confirmedBy
        withdrawnAt = w?.at
        openedAccountId = d.openedAccountId
        accountId = d.accountId
        establishedOn = d.establishedOn
        duplicateOfAccountId = d.duplicateOfAccountId
        duplicateDiscoveredAt = d.duplicateDiscoveredAt
        courtsNotifyBy = d.courtsNotifyBy
        escalationReason = d.escalation?.reason
        escalatedAt = d.escalation?.at
    }

    companion object {
        fun from(d: ProtectedAccountRequest) = ProtectedAccountRequestEntity().apply {
            id = d.id
            partyId = d.partyId
            debtorLegalName = d.debtorLegalName
            debtorEnforcedAccountId = d.enforcedAccountId
            declaredNoOtherProtectedAccount = d.declaredNoOtherProtectedAccount
            requestedOn = d.requestedOn
            dueBy = d.dueBy
            createdAt = d.createdAt
            copyFrom(d)
        }
    }
}
