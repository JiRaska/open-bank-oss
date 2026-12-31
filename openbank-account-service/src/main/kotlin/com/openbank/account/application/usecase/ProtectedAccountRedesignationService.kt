// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.ProtectedAccountChange
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.RedesignationDeadlinePort
import com.openbank.account.domain.event.ProtectedAccountDesignationRecordedEvent
import com.openbank.account.domain.event.ProtectedAccountDesignationRejectedEvent
import com.openbank.account.domain.event.ProtectedAccountEnforcedAccountRedesignatedEvent
import com.openbank.account.domain.event.ProtectedAccountRedesignationEscalatedEvent
import com.openbank.account.domain.event.ProtectedAccountRedesignationRequestedEvent
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.StaffActor
import com.openbank.libs.domain.calendar.AccountingClock
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** One page of the back-office work list; [hasMore] says whether page + 1 has rows. */
data class ProtectedAccountRequestPage(
    val items: List<ProtectedAccountRequest>,
    val page: Int,
    val size: Int,
    val hasMore: Boolean,
    val today: LocalDate,
)

/**
 * o.s.ř. §304c(4) re-designation of the enforced (source) account of an ESTABLISHED protected
 * account, plus the back-office work list. Statutory rules live in [ProtectedAccountRequest];
 * this class validates account ownership, computes the deadline and writes events.
 */
@ApplicationScoped
class ProtectedAccountRedesignationService(
    private val requests: ProtectedAccountRequestRepository,
    private val accounts: AccountRepository,
    private val deadlines: RedesignationDeadlinePort,
    private val clock: Clock,
) {
    private val accountingClock = AccountingClock.bank(clock)

    /** Legal officer: record the bank's written call on the debtor; the deadline is frozen now. */
    suspend fun requestRedesignation(
        id: UUID,
        by: StaffActor,
        letterReference: String,
        requestedOn: LocalDate,
    ): ProtectedAccountRequest {
        require(!accountingClock.isFuture(requestedOn)) { "requestedOn must not be in the future" }
        val deadline = deadlines.dueBy(requestedOn)
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            val updated = current.requestRedesignation(by, letterReference, requestedOn, deadline, now)
            val cycle = checkNotNull(updated.redesignation)
            ProtectedAccountChange(
                updated,
                listOf(
                    ProtectedAccountRedesignationRequestedEvent(
                        aggregateId = id,
                        version = EVENT_VERSION,
                        partyId = updated.partyId,
                        accountId = checkNotNull(updated.accountId),
                        currentEnforcedAccountId = updated.enforcedAccountId,
                        requestedBy = by.username,
                        requestedOn = requestedOn,
                        letterReference = letterReference,
                        dueBy = cycle.dueBy,
                        deadlineBasis = cycle.deadlineBasis,
                        occurredAt = now,
                    ),
                ),
            )
        }
    }

    /** Maker: record the debtor's signed designation of [accountId], which must be the debtor's own here. */
    suspend fun recordDesignation(
        id: UUID,
        by: StaffActor,
        accountId: UUID,
        documentReference: String,
    ): ProtectedAccountRequest {
        requireDebtorsOpenAccount(get(id).partyId, accountId)
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            val updated = current.recordDesignation(accountId, by, documentReference, now)
            ProtectedAccountChange(
                updated,
                listOf(
                    ProtectedAccountDesignationRecordedEvent(
                        aggregateId = id,
                        version = EVENT_VERSION,
                        partyId = updated.partyId,
                        designatedAccountId = accountId,
                        recordedBy = by.username,
                        documentReference = documentReference,
                        occurredAt = now,
                    ),
                ),
            )
        }
    }

    /** Checker: confirm (enforced account switches) or reject (back to REQUESTED) the designation. */
    suspend fun decideDesignation(
        id: UUID,
        by: StaffActor,
        confirm: Boolean,
        reason: String?,
        expectedVersion: Long,
    ): ProtectedAccountRequest {
        val before = get(id)
        before.requireReviewVersion(expectedVersion)
        val now = clock.instant()
        if (!confirm) {
            val why = requireNotNull(reason) { "reason is required" }
            return requests.transition(id, serializeDebtor = false) { current, _ ->
                current.requireReviewVersion(expectedVersion)
                val rejected = current.rejectDesignation(by, why, now)
                val rejectedAccount = checkNotNull(current.redesignation?.designation).accountId
                ProtectedAccountChange(
                    rejected,
                    listOf(
                        ProtectedAccountDesignationRejectedEvent(
                            id,
                            EVENT_VERSION,
                            rejected.partyId,
                            rejectedAccount,
                            by.username,
                            why,
                            now,
                        ),
                    ),
                )
            }
        }
        val today = accountingClock.today()
        return requests.transition(
            id = id,
            serializeDebtor = false,
            requiredOpenAccountId = before.redesignation?.designation?.accountId,
        ) { current, _ ->
            current.requireReviewVersion(expectedVersion)
            val done = current.confirmRedesignation(by, today, now)
            val cycle = checkNotNull(done.redesignation)
            val completion = checkNotNull(cycle.completion)
            ProtectedAccountChange(
                done,
                listOf(
                    ProtectedAccountEnforcedAccountRedesignatedEvent(
                        aggregateId = id,
                        version = EVENT_VERSION,
                        partyId = done.partyId,
                        accountId = checkNotNull(done.accountId),
                        previousEnforcedAccountId = completion.previousEnforcedAccountId,
                        enforcedAccountId = completion.designation.accountId,
                        requestedBy = cycle.requestedBy,
                        designatedBy = completion.designation.by,
                        confirmedBy = by.username,
                        documentReference = completion.designation.documentReference,
                        dueBy = cycle.dueBy,
                        completedOn = today,
                        completedLate = today.isAfter(cycle.dueBy),
                        occurredAt = now,
                    ),
                ),
            )
        }
    }

    /** Escalate one overdue re-designation; returns whether it was escalated. */
    suspend fun escalateIfOverdue(id: UUID): Boolean {
        val today = accountingClock.today()
        val now = clock.instant()
        var escalated = false
        requests.transition(id, serializeDebtor = false) { current, _ ->
            current.escalateRedesignationIfOverdue(today, now)?.let { updated ->
                escalated = true
                val cycle = checkNotNull(updated.redesignation)
                ProtectedAccountChange(
                    updated,
                    listOf(
                        ProtectedAccountRedesignationEscalatedEvent(
                            aggregateId = id,
                            version = EVENT_VERSION,
                            partyId = updated.partyId,
                            dueBy = cycle.dueBy,
                            redesignationStatus = cycle.status.name,
                            occurredAt = now,
                        ),
                    ),
                )
            }
        }
        return escalated
    }

    suspend fun overdueIds(limit: Int = SWEEP_BATCH, excluded: Set<UUID> = emptySet()): List<UUID> =
        requests.findOverdueRedesignationIds(accountingClock.today(), limit, excluded)

    suspend fun list(
        status: ProtectedAccountRequestStatus?,
        overdue: Boolean?,
        page: Int,
        size: Int,
    ): ProtectedAccountRequestPage {
        require(page in 0..MAX_PAGE) { "page must be between 0 and $MAX_PAGE" }
        require(size in 1..MAX_SIZE) { "size must be between 1 and $MAX_SIZE" }
        val today = accountingClock.today()
        val rows = requests.list(status, overdue, today, page, size)
        return ProtectedAccountRequestPage(rows.take(size), page, size, rows.size > size, today)
    }

    private fun ProtectedAccountRequest.requireReviewVersion(expectedVersion: Long) {
        if (version != expectedVersion) {
            throw AccountUpdateConflictException("The protected-account designation changed since review")
        }
    }

    private suspend fun get(id: UUID): ProtectedAccountRequest =
        requests.findById(id) ?: throw ProtectedAccountRequestNotFoundException(id)

    /** A foreign or unknown account answers exactly like a missing one (no enumeration). */
    private suspend fun requireDebtorsOpenAccount(party: UUID, accountId: UUID) {
        val account = accounts.findById(accountId)
        if (account == null || account.partyId != party) throw AccountNotFoundException("Account not found: $accountId")
        check(account.status != AccountStatus.CLOSED) { "the designated account is closed" }
    }

    private companion object {
        const val EVENT_VERSION = 1L
        const val SWEEP_BATCH = 200
        const val MAX_SIZE = 200
        const val MAX_PAGE = 10_000
    }
}
