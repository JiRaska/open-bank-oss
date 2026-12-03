// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.event

import com.openbank.account.domain.model.protectedaccount.EscalationReason
import com.openbank.libs.domain.event.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * Protected-account (o.s.ř. §304c–§304e) lifecycle events. All are NEW event types published on
 * the existing account outbox channel; no existing payload changes shape. The aggregate is the
 * protected-account REQUEST, not the account, so consumers key on `aggregateId` = request id and
 * read `accountId` once established.
 */

data class ProtectedAccountRequestedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    /** True when the court's §304d(3) notice is still outstanding — the request is held. */
    val awaitingCourtNotice: Boolean,
    override val occurredAt: Instant,
    val sourceService: String = SOURCE_SERVICE,
) : DomainEvent(occurredAt) {
    override val aggregateType = AGGREGATE_TYPE
    override val eventType = "ProtectedAccountRequested"
}

data class ProtectedAccountCourtNoticeReceivedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val receivedOn: LocalDate,
    val recordedBy: String,
    val sourceMessageId: String,
    val designatedAccountId: UUID?,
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

data class ProtectedAccountEstablishedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    val partyId: UUID,
    val accountId: UUID,
    val establishedOn: LocalDate,
    val dueBy: LocalDate,
    val establishedLate: Boolean,
    /** The account was under enforcement and passed only because the court notice designates it. */
    val enforcementExceptionApplied: Boolean = false,
    /** Four-eyes audit: who recorded the notice, who proposed, who approved — three identities. */
    val courtNoticeRecordedBy: String? = null,
    val proposedBy: String? = null,
    val approvedBy: String? = null,
    /** §304c(1): establishment and maintenance carry no fee. */
    val feeExempt: Boolean = true,
    /**
     * The account is outside general enforcement blocking (exekuční blokace) — only the rules of
     * §304d apply to it. Consumers that impose enforcement restrictions must exclude it.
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

private const val SOURCE_SERVICE = "account-service"
private const val AGGREGATE_TYPE = "ProtectedAccountRequest"
const val ENFORCEMENT_SCOPE_EXCLUDED = "EXCLUDED_FROM_GENERAL_ENFORCEMENT"
