// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.StatutoryCalendarPort
import com.openbank.account.domain.event.ProtectedAccountCourtNoticeReceivedEvent
import com.openbank.account.domain.event.ProtectedAccountDuplicateDetectedEvent
import com.openbank.account.domain.event.ProtectedAccountEscalatedEvent
import com.openbank.account.domain.event.ProtectedAccountEstablishedEvent
import com.openbank.account.domain.event.ProtectedAccountRequestedEvent
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.error.ResourceNotFoundException
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Czech protected account (chráněný účet, o.s.ř. §304c–§304e) — request intake, court-notice
 * gating, establishment on a debtor-owned account, duplicate detection and deadline escalation.
 * Statutory rules live in [ProtectedAccountRequest]; this class only orchestrates and persists.
 */
@ApplicationScoped
class ProtectedAccountService(
    private val requests: ProtectedAccountRequestRepository,
    private val accounts: AccountRepository,
    private val calendars: StatutoryCalendarPort,
    private val clock: Clock,
) {
    private val accountingClock = AccountingClock.bank(clock)

    suspend fun request(partyId: UUID, requestedOn: LocalDate, courtNotice: CourtNotice?): ProtectedAccountRequest {
        require(!accountingClock.isFuture(requestedOn)) { "requestedOn must not be in the future" }
        courtNotice?.let { require(!accountingClock.isFuture(it.receivedOn)) { "receivedOn must not be in the future" } }
        val now = clock.instant()
        val request = ProtectedAccountRequest.open(
            UUID.randomUUID(),
            partyId,
            requestedOn,
            courtNotice,
            calendars.czStatutory(),
            now,
        )
        val event = ProtectedAccountRequestedEvent(
            aggregateId = request.id,
            version = EVENT_VERSION,
            partyId = partyId,
            requestedOn = requestedOn,
            dueBy = request.dueBy,
            awaitingCourtNotice = courtNotice == null,
            occurredAt = now,
        )
        return requests.save(request, listOf(event))
    }

    suspend fun recordCourtNotice(id: UUID, notice: CourtNotice): ProtectedAccountRequest {
        require(!accountingClock.isFuture(notice.receivedOn)) { "receivedOn must not be in the future" }
        val updated = get(id).receiveCourtNotice(notice, calendars.czStatutory())
        val event = ProtectedAccountCourtNoticeReceivedEvent(
            aggregateId = id,
            version = EVENT_VERSION,
            partyId = updated.partyId,
            receivedOn = notice.receivedOn,
            dueBy = updated.dueBy,
            operationalDueBy = updated.operationalDueBy,
            late = updated.courtNoticeLate,
            occurredAt = clock.instant(),
        )
        return requests.save(updated, listOf(event))
    }

    /**
     * Designate [accountId] as the protected account. The account must be the debtor's own and
     * not closed; an ownership mismatch answers exactly like a missing account (no oracle).
     * Another protected account for the same debtor NEVER blocks this — §304c(1) makes the bank
     * notify the courts, and §304e(1) leaves the choice to the court.
     */
    suspend fun establish(id: UUID, accountId: UUID): ProtectedAccountRequest {
        val request = get(id)
        val account = accounts.findById(accountId)
        if (account == null || account.partyId != request.partyId) {
            throw AccountNotFoundException("Account not found: $accountId")
        }
        check(account.status != AccountStatus.CLOSED) { "a closed account cannot become a protected account" }
        requests.findByAccountId(accountId)?.let { existing ->
            check(existing.id == id) { "account is already designated as a protected account" }
        }
        val other = requests.findEstablishedByParty(request.partyId).firstOrNull { it.id != id }?.accountId
        val today = accountingClock.today()
        val established = request.establish(accountId, today, other)
        val now = clock.instant()
        val events = buildList {
            add(
                ProtectedAccountEstablishedEvent(
                    aggregateId = id,
                    version = EVENT_VERSION,
                    partyId = established.partyId,
                    accountId = accountId,
                    establishedOn = today,
                    dueBy = established.dueBy,
                    establishedLate = established.establishedLate,
                    occurredAt = now,
                ),
            )
            if (other != null) {
                add(
                    ProtectedAccountDuplicateDetectedEvent(
                        aggregateId = id,
                        version = EVENT_VERSION,
                        partyId = established.partyId,
                        accountId = accountId,
                        otherProtectedAccountId = other,
                        courtsNotifyBy = checkNotNull(established.courtsNotifyBy),
                        occurredAt = now,
                    ),
                )
            }
        }
        return requests.save(established, events)
    }

    suspend fun get(id: UUID): ProtectedAccountRequest =
        requests.findById(id) ?: throw ProtectedAccountRequestNotFoundException(id)

    /** Escalate every overdue request once. Returns how many were escalated. */
    suspend fun escalateOverdue(limit: Int = SWEEP_BATCH): Int {
        val today = accountingClock.today()
        val now = clock.instant()
        var escalated = 0
        for (request in requests.findOpenUnescalated(limit)) {
            val updated = request.escalateIfOverdue(today, now) ?: continue
            val escalation = checkNotNull(updated.escalation)
            requests.save(
                updated,
                listOf(
                    ProtectedAccountEscalatedEvent(
                        aggregateId = updated.id,
                        version = EVENT_VERSION,
                        partyId = updated.partyId,
                        reason = escalation.reason,
                        dueBy = updated.dueBy,
                        operationalDueBy = updated.operationalDueBy,
                        occurredAt = now,
                    ),
                ),
            )
            escalated++
        }
        return escalated
    }

    private companion object {
        const val EVENT_VERSION = 1L
        const val SWEEP_BATCH = 200
    }
}

class ProtectedAccountRequestNotFoundException(id: UUID) :
    ResourceNotFoundException("Protected-account request not found: $id", code = "PROTECTED_ACCOUNT_REQUEST_NOT_FOUND")
