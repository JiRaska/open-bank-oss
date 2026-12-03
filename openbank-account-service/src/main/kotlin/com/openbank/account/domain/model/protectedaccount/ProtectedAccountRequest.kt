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
     * Establish the protected account on [accountId]. [otherProtectedAccountId] is another
     * protected account the same debtor already holds at this bank; it never blocks establishment.
     */
    fun establish(accountId: UUID, on: LocalDate, otherProtectedAccountId: UUID?): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.READY) {
            "protected-account request $id cannot be established from $status"
        }
        require(otherProtectedAccountId != accountId) { "account $accountId is already a protected account" }
        return copy(
            status = ProtectedAccountRequestStatus.ESTABLISHED,
            accountId = accountId,
            establishedOn = on,
            duplicateOfAccountId = otherProtectedAccountId,
            courtsNotifyBy = otherProtectedAccountId?.let { on.plusDays(COURT_NOTIFICATION_DAYS) },
        )
    }

    /** Escalate once when the request is past its due date and still not established. */
    fun escalateIfOverdue(today: LocalDate, at: Instant): ProtectedAccountRequest? {
        if (escalation != null) return null
        val reason = when (status) {
            ProtectedAccountRequestStatus.ESTABLISHED -> return null
            ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE ->
                if (today.isAfter(dueBy)) EscalationReason.COURT_NOTICE_MISSING else return null
            ProtectedAccountRequestStatus.READY ->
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

enum class ProtectedAccountRequestStatus { AWAITING_COURT_NOTICE, READY, ESTABLISHED }

enum class EscalationReason { COURT_NOTICE_MISSING, ESTABLISHMENT_OVERDUE }

data class ProtectedAccountEscalation(val reason: EscalationReason, val at: Instant)

/** The court's §304d(3) notice that makes the bank's duty arise. */
data class CourtNotice(val reference: String, val receivedOn: LocalDate) {
    init {
        require(reference.isNotBlank()) { "court notice reference is required" }
        require(reference.length <= MAX_REFERENCE) { "court notice reference exceeds $MAX_REFERENCE characters" }
    }

    private companion object {
        const val MAX_REFERENCE = 128
    }
}
