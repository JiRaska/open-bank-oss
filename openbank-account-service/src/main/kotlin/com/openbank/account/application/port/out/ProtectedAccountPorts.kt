// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.RedesignationDeadline
import com.openbank.libs.domain.calendar.BusinessCalendar
import com.openbank.libs.domain.event.DomainEvent
import java.time.LocalDate
import java.util.UUID

/** A state change and the outbox events it emits; `null` from a [ProtectedAccountTransition] means no-op. */
data class ProtectedAccountChange(val request: ProtectedAccountRequest, val events: List<DomainEvent>)

/**
 * Runs inside the repository's transaction with the request row locked `FOR UPDATE`.
 * `otherEstablishedAccountId` is the account of another ESTABLISHED request of the same debtor,
 * read under the per-debtor advisory lock (only when the caller asked for it) — so two
 * concurrent openings for one debtor cannot both miss each other.
 */
fun interface ProtectedAccountTransition {
    fun apply(current: ProtectedAccountRequest, otherEstablishedAccountId: UUID?): ProtectedAccountChange?
}

interface ProtectedAccountRequestRepository {
    /** Insert a new request and its [events] to the outbox in ONE transaction. */
    suspend fun create(request: ProtectedAccountRequest, events: List<DomainEvent>): ProtectedAccountRequest

    /**
     * Load [id] `FOR UPDATE`, optionally lock [requiredOpenAccountId] and verify its debtor/open
     * state, optionally take the per-debtor advisory lock and read the debtor's other established
     * protected account, apply [transition], then write the row (versioned) and its events — all in
     * one transaction. The request row is always locked before the account row. Returns the stored
     * state, or the unchanged one on no-op.
     */
    suspend fun transition(
        id: UUID,
        serializeDebtor: Boolean,
        requiredOpenAccountId: UUID? = null,
        transition: ProtectedAccountTransition,
    ): ProtectedAccountRequest

    suspend fun findById(id: UUID): ProtectedAccountRequest?

    /** The request a court message is already recorded on, if any (one message ↔ one request). */
    suspend fun findIdBySourceMessage(sourceMessageId: String): UUID?

    /**
     * Ids of unescalated, unfinished requests already past their due date on [today]: held ones
     * past `dueBy`, the rest past `operationalDueBy`. Only those — the sweep never loads the
     * whole open book.
     */
    suspend fun findOverdueIds(today: LocalDate, limit: Int, excluded: Set<UUID>): List<UUID>

    /** Ids of unescalated, open §304c(4) re-designations already past their deadline on [today]. */
    suspend fun findOverdueRedesignationIds(today: LocalDate, limit: Int, excluded: Set<UUID>): List<UUID>

    /**
     * One page of requests, newest first, for the back-office work list. [status] and [overdue]
     * filter when non-null; "overdue" is evaluated against [today] exactly as [overdueOn] does.
     * Returns at most [size] + 1 rows so the caller can tell whether another page exists.
     */
    suspend fun list(
        status: ProtectedAccountRequestStatus?,
        overdue: Boolean?,
        today: LocalDate,
        page: Int,
        size: Int,
    ): List<ProtectedAccountRequest>
}

/**
 * Overdue for the work list: escalated, or past a deadline that is still running — the
 * establishment deadline while unfinished, or an open re-designation's deadline.
 */
fun ProtectedAccountRequest.overdueOn(today: LocalDate): Boolean {
    val finished = status == ProtectedAccountRequestStatus.ESTABLISHED ||
        status == ProtectedAccountRequestStatus.WITHDRAWN
    val cycle = redesignation?.takeIf { it.open }
    return escalation != null &&
        !finished ||
        !finished &&
        today.isAfter(
            if (status ==
                ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE
            ) {
                dueBy
            } else {
                operationalDueBy
            },
        ) ||
        cycle != null &&
        (cycle.escalatedAt != null || today.isAfter(cycle.dueBy))
}

/**
 * The §304c(4) re-designation deadline for a call made on [requestedOn]. The adapter evaluates it
 * with the shared legal-deadline evaluator (ADR-0395) and fails closed — it never guesses a date.
 */
fun interface RedesignationDeadlinePort {
    fun dueBy(requestedOn: LocalDate): RedesignationDeadline
}

/**
 * The working-day calendar for statutory (o.s.ř.) deadlines. A port, not a direct
 * `BusinessCalendar.certis()` call, because a clearing calendar and the statutory calendar are
 * different concepts that happen to share a holiday set today.
 */
fun interface StatutoryCalendarPort {
    fun czStatutory(): BusinessCalendar
}

/**
 * Was this court notice really received, and is it about THIS debtor? Matches the recorder's
 * `sourceMessageId` against the inbound data-box store: the message must exist, carry
 * [courtReference] and name [debtorPartyId]. VERIFIED only when all three hold.
 */
data class CourtNoticeVerificationResult(val verification: NoticeVerification, val evidenceVersion: String? = null)

fun interface CourtNoticeVerificationPort {
    suspend fun verify(
        sourceMessageId: String,
        courtReference: String,
        debtorPartyId: UUID,
    ): CourtNoticeVerificationResult
}
