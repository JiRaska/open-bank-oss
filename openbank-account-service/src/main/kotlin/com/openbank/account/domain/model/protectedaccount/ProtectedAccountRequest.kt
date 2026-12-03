// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.protectedaccount

import com.openbank.libs.domain.calendar.BusinessCalendar
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * A debtor's request for a Czech protected account (chráněný účet, o.s.ř. §304c–§304e).
 *
 * Pure domain: the statutory rules live here so they are testable without a database.
 *
 * - **Deadline (§304c(1))** — the bank establishes the account within five working days counted
 *   FROM THE REQUEST, never from the court notice. [dueBy] is that statutory anchor and never moves.
 * - **The duty needs the court notice (§304d(3))** — a request that arrives without it is held in
 *   [ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE] and escalated once [dueBy] passes; the
 *   bank does not establish on the debtor's word alone.
 * - **Late notice (design choice, documented in the threat model)** — a notice received after
 *   [dueBy] does NOT reset the statutory deadline. [dueBy] keeps recording the breach-relevant date
 *   as evidence, and an internal [operationalDueBy] of one working day after receipt drives the
 *   escalation sweep, so the account is established as soon as the bank is able to.
 * - **One per debtor (§304c(1), §304e(1))** — the bank never refuses because another protected
 *   account exists. It establishes, records the duplicate and must notify the courts within seven
 *   days ([courtsNotifyBy]); the court decides which account remains.
 * - **Maker-checker** — designating an account removes its funds from general enforcement, so
 *   one legal officer proposes the account ([proposeEstablishment]) and a DIFFERENT one approves
 *   it ([approveEstablishment]). The same identity can never do both.
 */
data class ProtectedAccountRequest(
    val id: UUID,
    val partyId: UUID,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    val status: ProtectedAccountRequestStatus,
    val courtNotice: CourtNotice?,
    val accountId: UUID?,
    val establishedOn: LocalDate?,
    val duplicateOfAccountId: UUID?,
    val courtsNotifyBy: LocalDate?,
    val escalation: ProtectedAccountEscalation?,
    val createdAt: Instant,
    val proposedAccountId: UUID? = null,
    val proposedBy: String? = null,
    val approvedBy: String? = null,
    /** The account was under enforcement and the court notice's designation let it through. */
    val enforcementExceptionApplied: Boolean = false,
    /** Optimistic-lock version, carried through so a stale write fails instead of overwriting. */
    val version: Long = 0,
) {
    /** True when the court notice reached the bank after the statutory deadline had run out. */
    val courtNoticeLate: Boolean get() = courtNotice != null && courtNotice.receivedOn.isAfter(dueBy)

    /** True when the account was established after the statutory deadline. */
    val establishedLate: Boolean get() = establishedOn != null && establishedOn.isAfter(dueBy)

    fun receiveCourtNotice(notice: CourtNotice, calendar: BusinessCalendar): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE) {
            "court notice already recorded for protected-account request $id"
        }
        return copy(
            status = ProtectedAccountRequestStatus.READY,
            courtNotice = notice,
            operationalDueBy = operationalDueBy(dueBy, notice, calendar),
            // A COURT_NOTICE_MISSING escalation is resolved by the notice; clearing it lets the
            // sweep escalate again if establishment itself then runs late. The escalation event
            // already in the outbox remains the record that it happened.
            escalation = null,
        )
    }

    /**
     * Maker step: a legal officer proposes [accountId]. The officer cannot be the one who
     * recorded the court notice — otherwise the maker could attest its own enforcement exception.
     */
    fun proposeEstablishment(accountId: UUID, by: String): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.READY) {
            "protected-account request $id cannot be proposed from $status"
        }
        require(by.isNotBlank()) { "maker identity is required" }
        if (by == courtNotice?.recordedBy) throw SameMakerCheckerException(id, "the maker recorded the court notice")
        return copy(
            status = ProtectedAccountRequestStatus.PENDING_APPROVAL,
            proposedAccountId = accountId,
            proposedBy = by,
        )
    }

    /**
     * Checker step: a DIFFERENT officer approves and the account is established. Every
     * eligibility fact is re-checked here against [account] as read inside the approving
     * transaction — anything may have changed since the proposal.
     * [otherProtectedAccountId] is another protected account the same debtor already holds at
     * this bank; it never blocks establishment.
     */
    fun approveEstablishment(
        by: String,
        on: LocalDate,
        otherProtectedAccountId: UUID?,
        account: EstablishmentFacts,
    ): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.PENDING_APPROVAL) {
            "protected-account request $id cannot be approved from $status"
        }
        val accountId = checkNotNull(proposedAccountId)
        fourEyesViolation(by)?.let { throw SameMakerCheckerException(id, it) }
        ineligibility(accountId, account)?.let { throw ProposedAccountIneligibleException(id, it) }
        require(otherProtectedAccountId != accountId) { "account $accountId is already a protected account" }
        return copy(
            status = ProtectedAccountRequestStatus.ESTABLISHED,
            accountId = accountId,
            establishedOn = on,
            approvedBy = by,
            enforcementExceptionApplied = account.underEnforcement && courtNotice?.designatedAccountId == accountId,
            duplicateOfAccountId = otherProtectedAccountId,
            courtsNotifyBy = otherProtectedAccountId?.let { on.plusDays(COURT_NOTIFICATION_DAYS) },
        )
    }

    private fun fourEyesViolation(by: String): String? = when (by) {
        proposedBy -> "the approver proposed the account"
        courtNotice?.recordedBy -> "the approver recorded the court notice"
        else -> null
    }

    private fun ineligibility(accountId: UUID, account: EstablishmentFacts): String? = when {
        !account.exists || account.partyId != partyId -> "account not found"
        account.closed -> "account is closed"
        account.underEnforcement && courtNotice?.designatedAccountId != accountId ->
            "account is under an enforcement restriction the court notice does not lift"
        else -> null
    }

    /** Escalate once when the request is past its due date and still not established. */
    fun escalateIfOverdue(today: LocalDate, at: Instant): ProtectedAccountRequest? {
        if (escalation != null) return null
        val reason = when (status) {
            ProtectedAccountRequestStatus.ESTABLISHED -> return null
            ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE ->
                if (today.isAfter(dueBy)) EscalationReason.COURT_NOTICE_MISSING else return null
            ProtectedAccountRequestStatus.READY, ProtectedAccountRequestStatus.PENDING_APPROVAL ->
                if (today.isAfter(operationalDueBy)) EscalationReason.ESTABLISHMENT_OVERDUE else return null
        }
        return copy(escalation = ProtectedAccountEscalation(reason, at))
    }

    companion object {
        /** §304c(1): five working days from the request. */
        const val ESTABLISHMENT_WORKING_DAYS = 5

        /** §304c(1): courts are notified of another protected account within seven days. */
        const val COURT_NOTIFICATION_DAYS = 7L

        fun dueBy(requestedOn: LocalDate, calendar: BusinessCalendar): LocalDate =
            calendar.addBusinessDays(requestedOn, ESTABLISHMENT_WORKING_DAYS)

        fun open(
            id: UUID,
            partyId: UUID,
            requestedOn: LocalDate,
            courtNotice: CourtNotice?,
            calendar: BusinessCalendar,
            at: Instant,
        ): ProtectedAccountRequest {
            val due = dueBy(requestedOn, calendar)
            return ProtectedAccountRequest(
                id = id,
                partyId = partyId,
                requestedOn = requestedOn,
                dueBy = due,
                operationalDueBy = courtNotice?.let { operationalDueBy(due, it, calendar) } ?: due,
                status = if (courtNotice == null) {
                    ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE
                } else {
                    ProtectedAccountRequestStatus.READY
                },
                courtNotice = courtNotice,
                accountId = null,
                establishedOn = null,
                duplicateOfAccountId = null,
                courtsNotifyBy = null,
                escalation = null,
                createdAt = at,
            )
        }

        private fun operationalDueBy(due: LocalDate, notice: CourtNotice, calendar: BusinessCalendar): LocalDate {
            val afterNotice = calendar.addBusinessDays(notice.receivedOn, 1)
            return if (afterNotice.isAfter(due)) afterNotice else due
        }
    }
}

enum class ProtectedAccountRequestStatus { AWAITING_COURT_NOTICE, READY, PENDING_APPROVAL, ESTABLISHED }

/** Four-eyes refused: the same identity holds two of recorder / maker / checker. */
class SameMakerCheckerException(id: UUID, why: String) :
    IllegalStateException("protected-account request $id: four-eyes refused, $why")

/** The proposed account is no longer eligible at approval time. */
class ProposedAccountIneligibleException(id: UUID, why: String) :
    IllegalStateException("protected-account request $id: $why")

/** Account facts read inside the approving transaction. */
data class EstablishmentFacts(
    val exists: Boolean,
    val partyId: UUID?,
    val closed: Boolean,
    val underEnforcement: Boolean,
)

enum class EscalationReason { COURT_NOTICE_MISSING, ESTABLISHMENT_OVERDUE }

data class ProtectedAccountEscalation(val reason: EscalationReason, val at: Instant)

/** The court's §304d(3) notice that makes the bank's duty arise. */
data class CourtNotice(
    val reference: String,
    val receivedOn: LocalDate,
    /**
     * The account the court's notice names, if any. Only a designated account may be established
     * while it is under an enforcement restriction (it is the account the court has decided on).
     */
    val designatedAccountId: UUID? = null,
    /** Who keyed the notice in; never the proposing officer. */
    val recordedBy: String,
    /** The inbound message (e.g. data-box / ISDS message id) the notice was taken from. */
    val sourceMessageId: String,
) {
    init {
        require(reference.isNotBlank()) { "court notice reference is required" }
        require(recordedBy.isNotBlank()) { "court notice recorder is required" }
        require(sourceMessageId.isNotBlank()) { "court notice source message id is required" }
        require(sourceMessageId.length <= MAX_REFERENCE) { "source message id exceeds $MAX_REFERENCE characters" }
        require(reference.length <= MAX_REFERENCE) { "court notice reference exceeds $MAX_REFERENCE characters" }
    }

    private companion object {
        const val MAX_REFERENCE = 128
    }
}
