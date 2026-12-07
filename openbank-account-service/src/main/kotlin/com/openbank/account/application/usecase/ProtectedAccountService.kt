// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.CourtNoticeVerificationPort
import com.openbank.account.application.port.out.ProtectedAccountChange
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.StatutoryCalendarPort
import com.openbank.account.domain.event.ProtectedAccountCourtNoticeReceivedEvent
import com.openbank.account.domain.event.ProtectedAccountDuplicateDetectedEvent
import com.openbank.account.domain.event.ProtectedAccountEscalatedEvent
import com.openbank.account.domain.event.ProtectedAccountEstablishedEvent
import com.openbank.account.domain.event.ProtectedAccountProposalRejectedEvent
import com.openbank.account.domain.event.ProtectedAccountRequestedEvent
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.DebtorRequestForm
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A court notice as keyed in, before the recorder identity and verification are attached. */
data class CourtNoticeInput(
    val reference: String,
    val receivedOn: LocalDate,
    val payerAccount: String,
    val enforcedAccount: String,
    val sourceMessageId: String,
)

/**
 * Czech protected account (chráněný účet, o.s.ř. §304c–§304e): request intake, court-notice
 * gating with message verification, maker-checker opening of a NEW fee-free account, reject and
 * withdraw paths, duplicate detection and deadline escalation. Statutory rules live in
 * [ProtectedAccountRequest]; this class orchestrates and persists.
 */
@ApplicationScoped
class ProtectedAccountService(
    private val requests: ProtectedAccountRequestRepository,
    private val opener: ProtectedAccountOpener,
    private val accounts: AccountRepository,
    private val calendars: StatutoryCalendarPort,
    private val verification: CourtNoticeVerificationPort,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.protected-account.require-verified-notice", defaultValue = "true")
    private val requireVerifiedNotice: Boolean,
) {
    private val accountingClock = AccountingClock.bank(clock)

    suspend fun request(form: DebtorRequestForm, notice: CourtNoticeInput?, recorder: String): ProtectedAccountRequest {
        require(!accountingClock.isFuture(form.requestedOn)) { "requestedOn must not be in the future" }
        // §304c(4): the enforced account must be the debtor's own here (a foreign one answers like
        // a missing one), and a debtor with several accounts here must name it.
        if (form.enforcedAccountId != null) {
            val enforced = accounts.findById(form.enforcedAccountId)
            if (enforced == null || enforced.partyId != form.partyId) {
                throw AccountNotFoundException("Account not found: ${form.enforcedAccountId}")
            }
        } else {
            val open = accounts.findByPartyId(form.partyId, MULTIPLE, null).count { it.status != AccountStatus.CLOSED }
            require(open < MULTIPLE) { "the debtor holds several accounts here: name the enforced account (§304c(4))" }
        }
        val courtNotice = notice?.let { toCourtNotice(it, recorder, form.partyId) }
        val now = clock.instant()
        val request = ProtectedAccountRequest.open(Ids.newId(), form, courtNotice, calendars.czStatutory(), now)
        val events = buildList {
            add(
                ProtectedAccountRequestedEvent(
                    aggregateId = request.id,
                    version = EVENT_VERSION,
                    partyId = form.partyId,
                    requestedOn = form.requestedOn,
                    dueBy = request.dueBy,
                    awaitingCourtNotice = courtNotice == null,
                    declaredNoOtherProtectedAccount = form.declaredNoOtherProtectedAccount,
                    occurredAt = now,
                ),
            )
            if (courtNotice != null) add(noticeEvent(request, courtNotice, now))
        }
        return requests.create(request, events)
    }

    suspend fun recordCourtNotice(id: UUID, input: CourtNoticeInput, recorder: String): ProtectedAccountRequest {
        val notice = toCourtNotice(input, recorder, get(id).partyId)
        val calendar = calendars.czStatutory()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            val updated = current.receiveCourtNotice(notice, calendar)
            ProtectedAccountChange(updated, listOf(noticeEvent(updated, notice, clock.instant())))
        }
    }

    suspend fun proposeOpening(id: UUID, maker: String): ProtectedAccountRequest =
        requests.transition(id, serializeDebtor = false) { current, _ ->
            ProtectedAccountChange(current.proposeOpening(maker), emptyList())
        }

    suspend fun reject(id: UUID, checker: String, reason: String): ProtectedAccountRequest {
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            val rejected = current.reject(checker, reason, now)
            ProtectedAccountChange(
                rejected,
                listOf(
                    ProtectedAccountProposalRejectedEvent(id, EVENT_VERSION, rejected.partyId, checker, reason, now),
                ),
            )
        }
    }

    /**
     * Checker: approve, then open the NEW account and complete. Approval re-validates four-eyes
     * and notice verification under the row lock. The opening uses an idempotency key derived from
     * the request, so if the process dies between opening and completion, the approver repeating
     * the call (status OPENING) resumes with the same account rather than opening a second one.
     */
    suspend fun approveOpening(id: UUID, checker: String): ProtectedAccountRequest {
        val current = get(id)
        val approved = if (current.status == ProtectedAccountRequestStatus.OPENING) {
            check(current.approvedBy == checker) { "only the approver can resume an interrupted opening" }
            current
        } else {
            requests.transition(id, serializeDebtor = false) { locked, _ ->
                ProtectedAccountChange(locked.approveOpening(checker, requireVerifiedNotice), emptyList())
            }
        }
        val opened = approved.openedAccountId ?: recordOpened(approved, opener.openVerified(approved, checker))
        val today = accountingClock.today()
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = true) { locked, other ->
            if (locked.status == ProtectedAccountRequestStatus.ESTABLISHED) return@transition null
            check(locked.openedAccountId == opened) { "opened account changed under the completion" }
            val done = locked.completeOpening(today, other, now)
            ProtectedAccountChange(done, establishedEvents(done, now))
        }
    }

    private suspend fun recordOpened(request: ProtectedAccountRequest, accountId: UUID): UUID {
        requests.transition(request.id, serializeDebtor = false) { locked, _ ->
            ProtectedAccountChange(locked.recordOpenedAccount(accountId), emptyList())
        }
        return accountId
    }

    suspend fun get(id: UUID): ProtectedAccountRequest =
        requests.findById(id) ?: throw ProtectedAccountRequestNotFoundException(id)

    /** Escalate one overdue request; returns whether it was escalated. */
    suspend fun escalateIfOverdue(id: UUID): Boolean {
        val today = accountingClock.today()
        val now = clock.instant()
        var escalated = false
        requests.transition(id, serializeDebtor = false) { current, _ ->
            current.escalateIfOverdue(today, now)?.let { updated ->
                escalated = true
                ProtectedAccountChange(
                    updated,
                    listOf(
                        ProtectedAccountEscalatedEvent(
                            aggregateId = id,
                            version = EVENT_VERSION,
                            partyId = updated.partyId,
                            reason = checkNotNull(updated.escalation).reason,
                            dueBy = updated.dueBy,
                            operationalDueBy = updated.operationalDueBy,
                            occurredAt = now,
                        ),
                    ),
                )
            }
        }
        return escalated
    }

    suspend fun overdueIds(limit: Int = SWEEP_BATCH): List<UUID> =
        requests.findOverdueIds(accountingClock.today(), limit)

    private suspend fun toCourtNotice(input: CourtNoticeInput, recorder: String, debtor: UUID): CourtNotice {
        require(!accountingClock.isFuture(input.receivedOn)) { "receivedOn must not be in the future" }
        // Friendly pre-check; the unique index on the source message is the binding control.
        check(requests.findIdBySourceMessage(input.sourceMessageId) == null) {
            "this court message is already recorded on another protected-account request"
        }
        return CourtNotice(
            reference = input.reference,
            receivedOn = input.receivedOn,
            payerAccount = input.payerAccount,
            enforcedAccount = input.enforcedAccount,
            recordedBy = recorder,
            sourceMessageId = input.sourceMessageId,
            verification = verification.verify(input.sourceMessageId, input.reference, debtor),
        )
    }

    private companion object {
        const val EVENT_VERSION = 1L
        const val SWEEP_BATCH = 200
        const val MULTIPLE = 2
        const val PROTECTED_ACCOUNT_CURRENCY = "CZK"
    }
}

private const val PROTECTED_EVENT_VERSION = 1L

private fun noticeEvent(request: ProtectedAccountRequest, notice: CourtNotice, now: Instant) =
    ProtectedAccountCourtNoticeReceivedEvent(
        aggregateId = request.id,
        version = PROTECTED_EVENT_VERSION,
        partyId = request.partyId,
        courtReference = notice.reference,
        receivedOn = notice.receivedOn,
        payerAccount = notice.payerAccount,
        enforcedAccount = notice.enforcedAccount,
        recordedBy = notice.recordedBy,
        sourceMessageId = notice.sourceMessageId,
        verification = notice.verification,
        dueBy = request.dueBy,
        operationalDueBy = request.operationalDueBy,
        late = request.courtNoticeLate,
        occurredAt = now,
    )

private fun establishedEvents(done: ProtectedAccountRequest, now: Instant) = buildList {
    val accountId = checkNotNull(done.accountId)
    add(
        ProtectedAccountEstablishedEvent(
            aggregateId = done.id,
            version = PROTECTED_EVENT_VERSION,
            partyId = done.partyId,
            accountId = accountId,
            establishedOn = checkNotNull(done.establishedOn),
            dueBy = done.dueBy,
            establishedLate = done.establishedLate,
            courtNoticeRecordedBy = checkNotNull(done.courtNotice).recordedBy,
            proposedBy = checkNotNull(done.proposedBy),
            approvedBy = checkNotNull(done.approvedBy),
            occurredAt = now,
        ),
    )
    done.duplicateOfAccountId?.let { other ->
        add(
            ProtectedAccountDuplicateDetectedEvent(
                aggregateId = done.id,
                version = PROTECTED_EVENT_VERSION,
                partyId = done.partyId,
                accountId = accountId,
                otherProtectedAccountId = other,
                discoveredAt = checkNotNull(done.duplicateDiscoveredAt),
                courtsNotifyBy = checkNotNull(done.courtsNotifyBy),
                occurredAt = now,
            ),
        )
    }
}

class ProtectedAccountRequestNotFoundException(id: UUID) :
    ResourceNotFoundException("Protected-account request not found: $id", code = "PROTECTED_ACCOUNT_REQUEST_NOT_FOUND")
