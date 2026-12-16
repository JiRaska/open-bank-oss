// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.event

import com.openbank.account.domain.model.protectedaccount.EscalationReason
import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.libs.domain.event.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * Protected-account (o.s.ř. §304c–§304e) lifecycle events. All are NEW event types published on
 * the existing account outbox channel; no existing payload changes shape. The aggregate is the
 * protected-account REQUEST, so consumers key on `aggregateId` = request id and read `accountId`
 * (the newly opened account) once established.
 */

data class ProtectedAccountRequestedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    /** True when the court's §304d(3) notice is still outstanding — the request is held. */
    val awaitingCourtNotice: Boolean,
    val declaredNoOtherProtectedAccount: Boolean,
    override val occurredAt: Instant,
    /** Additive v1 field: absent/null only when replaying events emitted before V45. */
    val requestedBy: String? = null,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountRequested"
}

/**
 * Audit data only. A funds-routing consumer MUST stay fail-closed disabled until payerAccount,
 * enforcedAccount and receivedOn are cryptographically/versionably bound to this signed evidence;
 * this event's fields alone are not authorization to move money.
 */
data class ProtectedAccountCourtNoticeReceivedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val courtReference: String,
    val receivedOn: LocalDate,
    val payerAccount: String,
    val enforcedAccount: String,
    val recordedBy: String,
    val sourceMessageId: String,
    val verification: NoticeVerification,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    /** The notice arrived after the statutory deadline; [dueBy] is unchanged as evidence. */
    val late: Boolean,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountCourtNoticeReceived"
}

data class ProtectedAccountProposalRejectedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val rejectedBy: String,
    val reason: String,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountProposalRejected"
}

data class ProtectedAccountRequestWithdrawnEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    /** Four-eyes: who recorded the debtor's withdrawal, and the different identity who confirmed it. */
    val requestedBy: String,
    val confirmedBy: String,
    val reason: String,
    /** Reference of the debtor's signed withdrawal document. */
    val documentReference: String,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountRequestWithdrawn"
}

data class ProtectedAccountEstablishedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    /** The NEW account opened for this purpose. */
    val accountId: UUID,
    val establishedOn: LocalDate,
    val dueBy: LocalDate,
    val establishedLate: Boolean,
    /** Four-eyes audit: three distinct identities. */
    val courtNoticeRecordedBy: String,
    val proposedBy: String,
    val approvedBy: String,
    /** §304c(1): opening and maintenance carry no fee. */
    val feeExempt: Boolean = true,
    /**
     * The account is outside general enforcement blocking (exekuční blokace) — only §304d applies.
     * Consumers that impose enforcement restrictions must exclude it.
     */
    val enforcementScope: String = ENFORCEMENT_SCOPE_EXCLUDED,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountEstablished"
}

/** The debtor now holds more than one protected account here; the courts must be told (§304c(1)). */
data class ProtectedAccountDuplicateDetectedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val accountId: UUID,
    val otherProtectedAccountId: UUID,
    val discoveredAt: Instant,
    val courtsNotifyBy: LocalDate,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountDuplicateDetected"
}

data class ProtectedAccountEscalatedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val reason: EscalationReason,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountEscalated"
}

/** §304c(4): the bank called on the debtor to designate a new enforced account by [dueBy]. */
data class ProtectedAccountRedesignationRequestedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val accountId: UUID,
    val currentEnforcedAccountId: UUID?,
    val requestedBy: String,
    val requestedOn: LocalDate,
    val letterReference: String,
    val dueBy: LocalDate,
    /** Provenance of [dueBy]: pack requirement + revision, or configuration, and its verification. */
    val deadlineBasis: String,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountRedesignationRequested"
}

/** The debtor's signed designation was recorded and awaits a second identity. Not yet effective. */
data class ProtectedAccountDesignationRecordedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val designatedAccountId: UUID,
    val recordedBy: String,
    val documentReference: String,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountDesignationRecorded"
}

data class ProtectedAccountDesignationRejectedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val rejectedAccountId: UUID,
    val rejectedBy: String,
    val reason: String,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountDesignationRejected"
}

/**
 * The enforced (source) account of an established protected account switched (§304c(4)). This is
 * the event a funds-routing consumer switches on: read [enforcedAccountId], never the designation
 * event. Both ids were validated as the debtor's own accounts at this bank.
 */
data class ProtectedAccountEnforcedAccountRedesignatedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val accountId: UUID,
    val previousEnforcedAccountId: UUID?,
    val enforcedAccountId: UUID,
    /** Four-eyes audit: the caller, the designation recorder and a different confirmer. */
    val requestedBy: String,
    val designatedBy: String,
    val confirmedBy: String,
    val documentReference: String,
    val dueBy: LocalDate,
    val completedOn: LocalDate,
    val completedLate: Boolean,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountEnforcedAccountRedesignated"
}

data class ProtectedAccountRedesignationEscalatedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val dueBy: LocalDate,
    /** REQUESTED (no designation yet) or DESIGNATED (awaiting the confirmer). */
    val redesignationStatus: String,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountRedesignationEscalated"
}

/** Durable audit fact committed atomically with the client-document tombstone. */
data class ClientDocumentErasedEvent(
    override val aggregateId: UUID,
    val requestId: UUID?,
    val actorId: String,
    val actorType: String,
    val reason: String,
    override val occurredAt: Instant,
    val operation: String = "account.protected.client-document-erase",
    val channel: String,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val version = 1L
    override val aggregateType = "protected-account-client-document"
    override val eventType = "ClientDocumentErased"
}

private const val SOURCE_SERVICE = "account-service"
private const val AGGREGATE_TYPE = "ProtectedAccountRequest"
const val ENFORCEMENT_SCOPE_EXCLUDED = "EXCLUDED_FROM_GENERAL_ENFORCEMENT"
