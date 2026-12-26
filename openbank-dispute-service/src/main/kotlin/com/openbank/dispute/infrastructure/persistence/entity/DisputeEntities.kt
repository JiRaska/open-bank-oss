// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.persistence.entity

import com.openbank.dispute.domain.model.DisputeResolution
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.RemediationOutcome
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.hibernate.reactive.panache.PanacheEntityBase
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

@Entity
@Table(name = "disputes")
class DisputeEntity : PanacheEntityBase() {
    @Id
    @Column(columnDefinition = "uuid")
    var id: UUID = Ids.newId()

    @Column(name = "reference", unique = true)
    var reference: String = ""

    @Column(name = "transaction_id", columnDefinition = "uuid")
    var transactionId: UUID = Ids.newId()

    @Column(name = "account_id", columnDefinition = "uuid")
    var accountId: UUID = Ids.newId()

    @Column(name = "party_id", columnDefinition = "uuid")
    var partyId: UUID = Ids.newId()

    @Column(name = "dispute_type")
    @Enumerated(EnumType.STRING)
    var disputeType: DisputeType = DisputeType.OTHER

    @Column(name = "status")
    @Enumerated(EnumType.STRING)
    var status: DisputeStatus = DisputeStatus.OPEN

    @Column(name = "resolution")
    @Enumerated(EnumType.STRING)
    var resolution: DisputeResolution = DisputeResolution.PENDING

    @Column(name = "amount", precision = 20, scale = 4)
    var amount: BigDecimal = BigDecimal.ZERO

    @Column(name = "currency", length = 3)
    var currency: String = "EUR"

    @Column(name = "description", columnDefinition = "TEXT")
    var description: String? = null

    @Column(name = "merchant_name")
    var merchantName: String? = null

    @Column(name = "merchant_id")
    var merchantId: String? = null

    @Column(name = "transaction_date")
    var transactionDate: LocalDate = LocalDate.EPOCH

    @Column(name = "filing_date")
    var filingDate: LocalDate = LocalDate.EPOCH

    @Column(name = "resolution_deadline")
    var resolutionDeadline: LocalDate? = null

    @Column(name = "resolved_at")
    var resolvedAt: OffsetDateTime? = null

    @Column(name = "resolved_by")
    var resolvedBy: String? = null

    @Column(name = "chargeback_amount", precision = 20, scale = 4)
    var chargebackAmount: BigDecimal? = null

    @Column(name = "remediation_outcome")
    @Enumerated(EnumType.STRING)
    var remediationOutcome: RemediationOutcome? = null

    @Column(name = "remediation_amount", precision = 20, scale = 4)
    var remediationAmount: BigDecimal? = null

    @Column(name = "refund_status")
    var refundStatus: String? = null

    @Column(name = "refund_due_date")
    var refundDueDate: LocalDate? = null

    @Column(name = "refund_decided_by")
    var refundDecidedBy: String? = null

    @Column(name = "refund_approved_by")
    var refundApprovedBy: String? = null

    @Column(name = "refund_transaction_id", columnDefinition = "uuid")
    var refundTransactionId: UUID? = null

    @Column(name = "refund_reason")
    var refundReason: String? = null

    @Column(name = "refund_attempt", nullable = false)
    var refundAttempt: Int = 0

    @Column(name = "refund_manual_reference")
    var refundManualReference: String? = null

    @Column(name = "refund_manual_recorded_by")
    var refundManualRecordedBy: String? = null

    @Column(name = "refund_manual_confirmed_by")
    var refundManualConfirmedBy: String? = null

    @Column(name = "refund_revision", nullable = false)
    var refundRevision: Int = 0

    /** JSON array of names, null when empty. */
    @Column(name = "refund_changed_by", columnDefinition = "TEXT")
    var refundChangedBy: String? = null

    @Column(name = "created_at")
    var createdAt: OffsetDateTime = OffsetDateTime.MIN

    @Column(name = "updated_at")
    var updatedAt: OffsetDateTime = OffsetDateTime.MIN
}

@Entity
@Table(name = "dispute_evidence")
class DisputeEvidenceEntity : PanacheEntityBase() {
    @Id
    @Column(columnDefinition = "uuid")
    var id: UUID = Ids.newId()

    @Column(name = "dispute_id", columnDefinition = "uuid")
    var disputeId: UUID = Ids.newId()

    @Column(name = "submitted_by")
    var submittedBy: String = ""

    @Column(name = "evidence_type")
    var evidenceType: String = ""

    @Column(name = "description", columnDefinition = "TEXT")
    var description: String? = null

    @Column(name = "file_reference")
    var fileReference: String? = null

    @Column(name = "submitted_at")
    var submittedAt: OffsetDateTime = OffsetDateTime.MIN

    @Column(name = "sequence", nullable = false)
    var sequence: Long = 0

    @Column(name = "prev_hash")
    var prevHash: String? = null

    @Column(name = "record_hash")
    var recordHash: String? = null

    /** NULL = legacy canonical form (pre-V12); see `EvidenceChain.HASH_VERSION_ID_MICROS`. */
    @Column(name = "hash_version")
    var hashVersion: Short? = null
}

@Entity
@Table(name = "dispute_timeline")
class DisputeTimelineEntity : PanacheEntityBase() {
    @Id
    @Column(columnDefinition = "uuid")
    var id: UUID = Ids.newId()

    @Column(name = "dispute_id", columnDefinition = "uuid")
    var disputeId: UUID = Ids.newId()

    @Column(name = "event_type")
    var eventType: String = ""

    @Column(name = "description", columnDefinition = "TEXT")
    var description: String = ""

    @Column(name = "actor")
    var actor: String? = null

    @Column(name = "created_at")
    var createdAt: OffsetDateTime = OffsetDateTime.MIN
}
