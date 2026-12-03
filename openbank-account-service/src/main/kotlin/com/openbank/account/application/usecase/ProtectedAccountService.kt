// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.out.CourtNoticeVerificationPort
import com.openbank.account.application.port.out.ProtectedAccountChange
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.StatutoryCalendarPort
import com.openbank.account.domain.event.ProtectedAccountCourtNoticeReceivedEvent
import com.openbank.account.domain.event.ProtectedAccountDuplicateDetectedEvent
import com.openbank.account.domain.event.ProtectedAccountEscalatedEvent
import com.openbank.account.domain.event.ProtectedAccountEstablishedEvent
import com.openbank.account.domain.event.ProtectedAccountProposalRejectedEvent
import com.openbank.account.domain.event.ProtectedAccountRequestWithdrawnEvent
import com.openbank.account.domain.event.ProtectedAccountRequestedEvent
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.DebtorRequestForm
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.money.CurrencyCode
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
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
    private val accounts: AccountUseCase,
    private val calendars: StatutoryCalendarPort,
    private val verification: CourtNoticeVerificationPort,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.protected-account.product-id")
    private val productId: Optional<String>,
    @ConfigProperty(name = "openbank.protected-account.require-verified-notice", defaultValue = "true")
    private val requireVerifiedNotice: Boolean,
) {
    private val accountingClock = AccountingClock.bank(clock)

    suspend fun request(form: DebtorRequestForm, notice: CourtNoticeInput?, recorder: String): ProtectedAccountRequest {
        require(!accountingClock.isFuture(form.requestedOn)) { "requestedOn must not be in the future" }
        val courtNotice = notice?.let { toCourtNotice(it, recorder) }
        val now = clock.instant()
        val request = ProtectedAccountRequest.open(UUID.randomUUID(), form, courtNotice, calendars.czStatutory(), now)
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
        val notice = toCourtNotice(input, recorder)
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

    suspend fun withdraw(id: UUID, by: String, reason: String): ProtectedAccountRequest {
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            val withdrawn = current.withdraw(by, reason, now)
            ProtectedAccountChange(
                withdrawn,
                listOf(ProtectedAccountRequestWithdrawnEvent(id, EVENT_VERSION, withdrawn.partyId, by, reason, now)),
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
        val product = productId.map(UUID::fromString).orElseThrow {
            IllegalStateException("openbank.protected-account.product-id is not configured")
        }
        val account = accounts.openAccount(
            OpenAccountCommand(
                idempotencyKey = "protected-account-$id",
                partyId = approved.partyId,
                productId = product,
                accountType = AccountType.CURRENT,
                currency = CurrencyCode.of(PROTECTED_ACCOUNT_CURRENCY),
                requestedBy = UUID.nameUUIDFromBytes(checker.toByteArray()),
                legalName = approved.debtorLegalName,
            ),
        )
        val today = accountingClock.today()
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = true) { locked, other ->
            if (locked.status == ProtectedAccountRequestStatus.ESTABLISHED) return@transition null
            val done = locked.completeOpening(account.id, today, other, now)
            ProtectedAccountChange(done, establishedEvents(done, now))
        }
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

    private suspend fun toCourtNotice(input: CourtNoticeInput, recorder: String): CourtNotice {
        require(!accountingClock.isFuture(input.receivedOn)) { "receivedOn must not be in the future" }
        return CourtNotice(
            reference = input.reference,
            receivedOn = input.receivedOn,
            payerAccount = input.payerAccount,
            enforcedAccount = input.enforcedAccount,
            recordedBy = recorder,
            sourceMessageId = input.sourceMessageId,
            verification = verification.verify(input.sourceMessageId, input.reference),
        )
    }

    private companion object {
        const val EVENT_VERSION = 1L
        const val SWEEP_BATCH = 200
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
