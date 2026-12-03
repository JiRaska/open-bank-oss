// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.entity

import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.EscalationReason
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountEscalation
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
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
    var courtNoticeReference: String? = null

    @Column(name = "court_notice_received_on")
    var courtNoticeReceivedOn: LocalDate? = null

    @Column(name = "court_notice_designated_account_id")
    var courtNoticeDesignatedAccountId: UUID? = null

    @Column(name = "court_notice_recorded_by")
    var courtNoticeRecordedBy: String? = null

    @Column(name = "court_notice_source_message_id")
    var courtNoticeSourceMessageId: String? = null

    @Column(name = "enforcement_exception_applied", nullable = false)
    var enforcementExceptionApplied: Boolean = false

    @Column(name = "account_id")
    var accountId: UUID? = null

    @Column(name = "established_on")
    var establishedOn: LocalDate? = null

    @Column(name = "duplicate_of_account_id")
    var duplicateOfAccountId: UUID? = null

    @Column(name = "courts_notify_by")
    var courtsNotifyBy: LocalDate? = null

    @Enumerated(EnumType.STRING)
    @Column(name = "escalation_reason")
    var escalationReason: EscalationReason? = null

    @Column(name = "escalated_at")
    var escalatedAt: Instant? = null

    @Column(name = "created_at", nullable = false)
    lateinit var createdAt: Instant

    @Column(name = "proposed_account_id")
    var proposedAccountId: UUID? = null

    @Column(name = "proposed_by")
    var proposedBy: String? = null

    @Column(name = "approved_by")
    var approvedBy: String? = null

    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0

    fun toDomain(): ProtectedAccountRequest = ProtectedAccountRequest(
        id = id,
        partyId = partyId,
        requestedOn = requestedOn,
        dueBy = dueBy,
        operationalDueBy = operationalDueBy,
        status = status,
        courtNotice = courtNoticeReference?.let {
            CourtNotice(
                it,
                checkNotNull(courtNoticeReceivedOn),
                courtNoticeDesignatedAccountId,
                checkNotNull(courtNoticeRecordedBy),
                checkNotNull(courtNoticeSourceMessageId),
            )
        },
        accountId = accountId,
        establishedOn = establishedOn,
        duplicateOfAccountId = duplicateOfAccountId,
        courtsNotifyBy = courtsNotifyBy,
        escalation = escalationReason?.let { ProtectedAccountEscalation(it, checkNotNull(escalatedAt)) },
        createdAt = createdAt,
        proposedAccountId = proposedAccountId,
        proposedBy = proposedBy,
        approvedBy = approvedBy,
        enforcementExceptionApplied = enforcementExceptionApplied,
        version = version,
    )

    companion object {
        fun from(d: ProtectedAccountRequest) = ProtectedAccountRequestEntity().apply {
            id = d.id
            partyId = d.partyId
            requestedOn = d.requestedOn
            dueBy = d.dueBy
            operationalDueBy = d.operationalDueBy
            status = d.status
            courtNoticeReference = d.courtNotice?.reference
            courtNoticeReceivedOn = d.courtNotice?.receivedOn
            accountId = d.accountId
            establishedOn = d.establishedOn
            duplicateOfAccountId = d.duplicateOfAccountId
            courtsNotifyBy = d.courtsNotifyBy
            escalationReason = d.escalation?.reason
            escalatedAt = d.escalation?.at
            createdAt = d.createdAt
            courtNoticeDesignatedAccountId = d.courtNotice?.designatedAccountId
            proposedAccountId = d.proposedAccountId
            proposedBy = d.proposedBy
            approvedBy = d.approvedBy
            enforcementExceptionApplied = d.enforcementExceptionApplied
            courtNoticeRecordedBy = d.courtNotice?.recordedBy
            courtNoticeSourceMessageId = d.courtNotice?.sourceMessageId
            version = d.version
        }
    }
}
