// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.entity

import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.Designation
import com.openbank.account.domain.model.protectedaccount.EscalationReason
import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountEscalation
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.Redesignation
import com.openbank.account.domain.model.protectedaccount.RedesignationCompletion
import com.openbank.account.domain.model.protectedaccount.RedesignationStatus
import com.openbank.account.domain.model.protectedaccount.Rejection
import com.openbank.account.domain.model.protectedaccount.StaffSubjects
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

    // §304c(4) re-designation: the CURRENT cycle only (V44). Events carry every past cycle.
    @Enumerated(EnumType.STRING)
    @Column(name = "redesignation_status")
    var redesignationStatus: RedesignationStatus? = null

    @Column(name = "redesignation_requested_by")
    var redesignationRequestedBy: String? = null

    @Column(name = "redesignation_requested_on")
    var redesignationRequestedOn: LocalDate? = null

    @Column(name = "redesignation_letter_ref")
    var redesignationLetterRef: String? = null

    @Column(name = "redesignation_due_by")
    var redesignationDueBy: LocalDate? = null

    @Column(name = "redesignation_deadline_basis")
    var redesignationDeadlineBasis: String? = null

    @Column(name = "redesignation_requested_at")
    var redesignationRequestedAt: Instant? = null

    @Column(name = "redesignation_account_id")
    var redesignationAccountId: UUID? = null

    @Column(name = "redesignation_designated_by")
    var redesignationDesignatedBy: String? = null

    @Column(name = "redesignation_document_ref")
    var redesignationDocumentRef: String? = null

    @Column(name = "redesignation_designated_at")
    var redesignationDesignatedAt: Instant? = null

    @Column(name = "redesignation_rejected_by")
    var redesignationRejectedBy: String? = null

    @Column(name = "redesignation_rejection_reason")
    var redesignationRejectionReason: String? = null

    @Column(name = "redesignation_rejected_at")
    var redesignationRejectedAt: Instant? = null

    @Column(name = "redesignation_confirmed_by")
    var redesignationConfirmedBy: String? = null

    @Column(name = "redesignation_previous_account_id")
    var redesignationPreviousAccountId: UUID? = null

    @Column(name = "redesignation_completed_on")
    var redesignationCompletedOn: LocalDate? = null

    @Column(name = "redesignation_completed_at")
    var redesignationCompletedAt: Instant? = null

    @Column(name = "redesignation_escalated_at")
    var redesignationEscalatedAt: Instant? = null

    @Column(name = "created_at", nullable = false)
    lateinit var createdAt: Instant

    @Column(name = "requested_by")
    var requestedBy: String? = null

    // Token `sub` behind each username above (V50); null on a step recorded before it.
    @Column(name = "court_notice_recorded_by_sub")
    var noticeRecordedBySub: String? = null

    @Column(name = "proposed_by_sub")
    var proposedBySub: String? = null

    @Column(name = "approved_by_sub")
    var approvedBySub: String? = null

    @Column(name = "withdrawal_requested_by_sub")
    var withdrawalRequestedBySub: String? = null

    @Column(name = "withdrawal_confirmed_by_sub")
    var withdrawalConfirmedBySub: String? = null

    @Column(name = "redesignation_requested_by_sub")
    var redesignationRequestedBySub: String? = null

    @Column(name = "redesignation_designated_by_sub")
    var redesignationDesignatedBySub: String? = null

    @Column(name = "redesignation_confirmed_by_sub")
    var redesignationConfirmedBySub: String? = null

    // Usernames of who first took a step that was taken again for want of a `sub`.
    @Column(name = "court_notice_superseded_recorded_by")
    var noticeSupersededRecordedBy: String? = null

    @Column(name = "redesignation_superseded_requested_by")
    var redesignationSupersededRequestedBy: String? = null

    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0

    fun toDomain(): ProtectedAccountRequest = ProtectedAccountRequest(
        id = id,
        partyId = partyId,
        debtorLegalName = debtorLegalName,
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
        requestedBy = requestedBy,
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
        enforcedAccountId = debtorEnforcedAccountId,
        redesignation = redesignationStatus?.let { redesignationToDomain(it) },
        subjects = subjectsToDomain(),
        version = version,
    )

    private fun subjectsToDomain() = StaffSubjects(
        noticeRecorder = noticeRecordedBySub,
        proposer = proposedBySub,
        approver = approvedBySub,
        withdrawalRequester = withdrawalRequestedBySub,
        withdrawalConfirmer = withdrawalConfirmedBySub,
        redesignationRequester = redesignationRequestedBySub,
        designationRecorder = redesignationDesignatedBySub,
        redesignationConfirmer = redesignationConfirmedBySub,
        supersededNoticeRecorder = noticeSupersededRecordedBy,
        supersededRedesignationRequester = redesignationSupersededRequestedBy,
    )

    private fun redesignationToDomain(status: RedesignationStatus): Redesignation {
        val designation = redesignationAccountId?.let {
            Designation(
                accountId = it,
                by = checkNotNull(redesignationDesignatedBy),
                documentReference = checkNotNull(redesignationDocumentRef),
                at = checkNotNull(redesignationDesignatedAt),
            )
        }
        return Redesignation(
            status = status,
            requestedBy = checkNotNull(redesignationRequestedBy),
            requestedOn = checkNotNull(redesignationRequestedOn),
            letterReference = checkNotNull(redesignationLetterRef),
            dueBy = checkNotNull(redesignationDueBy),
            deadlineBasis = checkNotNull(redesignationDeadlineBasis),
            requestedAt = checkNotNull(redesignationRequestedAt),
            designation = designation.takeIf { status == RedesignationStatus.DESIGNATED },
            lastRejection = redesignationRejectedBy?.let {
                Rejection(it, checkNotNull(redesignationRejectionReason), checkNotNull(redesignationRejectedAt))
            },
            completion = redesignationConfirmedBy?.let {
                RedesignationCompletion(
                    designation = checkNotNull(designation),
                    confirmedBy = it,
                    previousEnforcedAccountId = redesignationPreviousAccountId,
                    completedOn = checkNotNull(redesignationCompletedOn),
                    at = checkNotNull(redesignationCompletedAt),
                )
            },
            escalatedAt = redesignationEscalatedAt,
        )
    }

    private fun copyRedesignation(r: Redesignation?) {
        val designation = r?.designation ?: r?.completion?.designation
        redesignationStatus = r?.status
        redesignationRequestedBy = r?.requestedBy
        redesignationRequestedOn = r?.requestedOn
        redesignationLetterRef = r?.letterReference
        redesignationDueBy = r?.dueBy
        redesignationDeadlineBasis = r?.deadlineBasis
        redesignationRequestedAt = r?.requestedAt
        redesignationAccountId = designation?.accountId
        redesignationDesignatedBy = designation?.by
        redesignationDocumentRef = designation?.documentReference
        redesignationDesignatedAt = designation?.at
        redesignationRejectedBy = r?.lastRejection?.by
        redesignationRejectionReason = r?.lastRejection?.reason
        redesignationRejectedAt = r?.lastRejection?.at
        redesignationConfirmedBy = r?.completion?.confirmedBy
        redesignationPreviousAccountId = r?.completion?.previousEnforcedAccountId
        redesignationCompletedOn = r?.completion?.completedOn
        redesignationCompletedAt = r?.completion?.at
        redesignationEscalatedAt = r?.escalatedAt
    }

    private fun copySubjects(s: StaffSubjects) {
        noticeRecordedBySub = s.noticeRecorder
        proposedBySub = s.proposer
        approvedBySub = s.approver
        withdrawalRequestedBySub = s.withdrawalRequester
        withdrawalConfirmedBySub = s.withdrawalConfirmer
        redesignationRequestedBySub = s.redesignationRequester
        redesignationDesignatedBySub = s.designationRecorder
        redesignationConfirmedBySub = s.redesignationConfirmer
        noticeSupersededRecordedBy = s.supersededNoticeRecorder
        redesignationSupersededRequestedBy = s.supersededRedesignationRequester
    }

    /** Copy every mutable fact of [d] onto this (possibly managed) entity; the version is untouched. */
    fun copyFrom(d: ProtectedAccountRequest): ProtectedAccountRequestEntity = apply {
        requestedBy = d.requestedBy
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
        debtorEnforcedAccountId = d.enforcedAccountId
        copyRedesignation(d.redesignation)
        copySubjects(d.subjects)
    }

    companion object {
        fun from(d: ProtectedAccountRequest) = ProtectedAccountRequestEntity().apply {
            id = d.id
            partyId = d.partyId
            debtorLegalName = d.debtorLegalName
            declaredNoOtherProtectedAccount = d.declaredNoOtherProtectedAccount
            requestedOn = d.requestedOn
            dueBy = d.dueBy
            createdAt = d.createdAt
            copyFrom(d)
        }
    }
}
