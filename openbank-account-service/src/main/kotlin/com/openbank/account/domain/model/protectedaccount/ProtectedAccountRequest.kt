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
 * - **What is established (§304c(1))** — the bank OPENS a new, dedicated, fee-free account by
 *   contract. It never re-labels an existing account: no account under enforcement can be
 *   shielded this way, and neither the debtor nor the court designates one.
 * - **Deadline (§304c(1))** — five working days counted FROM THE REQUEST. [dueBy] never moves.
 * - **The duty needs the court notice (§304d(3))** — without it the request is held in
 *   [ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE] and escalated once [dueBy] passes. The
 *   notice names the PAYER's account and the debtor's ENFORCED account.
 * - **Late notice (documented choice)** — a notice received after [dueBy] does not reset it
 *   (kept as breach evidence); [operationalDueBy] = next working day after receipt drives escalation.
 * - **One per debtor (§304c(1), §304e(1))** — the debtor declares having no other protected
 *   account; the bank never refuses because one exists. It records the duplicate when it
 *   DISCOVERS it and must notify the courts within seven days of that discovery.
 * - **Three identities** — intake/counsel records the notice, an officer proposes the opening, a
 *   different approver approves it. No identity holds two of those roles on one request.
 * - **No dead ends** — an approver may reject a proposal (back to READY for a new proposal); the
 *   request may be withdrawn at any point before the account is being opened.
 */
data class ProtectedAccountRequest(
    val id: UUID,
    val partyId: UUID,
    val debtorLegalName: String,
    /** The debtor's §304c(1) declaration that no other protected account exists. */
    val declaredNoOtherProtectedAccount: Boolean,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    val status: ProtectedAccountRequestStatus,
    val courtNotice: CourtNotice?,
    val createdAt: Instant,
    val proposedBy: String? = null,
    val approvedBy: String? = null,
    val lastRejection: Rejection? = null,
    val withdrawal: Withdrawal? = null,
    val accountId: UUID? = null,
    val establishedOn: LocalDate? = null,
    val duplicateOfAccountId: UUID? = null,
    val duplicateDiscoveredAt: Instant? = null,
    val courtsNotifyBy: LocalDate? = null,
    val escalation: ProtectedAccountEscalation? = null,
    /** Optimistic-lock version, carried through so a stale write fails instead of overwriting. */
    val version: Long = 0,
) {
    val courtNoticeLate: Boolean get() = courtNotice != null && courtNotice.receivedOn.isAfter(dueBy)

    val establishedLate: Boolean get() = establishedOn != null && establishedOn.isAfter(dueBy)

    fun receiveCourtNotice(notice: CourtNotice, calendar: BusinessCalendar): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE) {
            "court notice already recorded for protected-account request $id"
        }
        return copy(
            status = ProtectedAccountRequestStatus.READY,
            courtNotice = notice,
            operationalDueBy = operationalDueBy(dueBy, notice, calendar),
            // A COURT_NOTICE_MISSING escalation is resolved by the notice; the escalation event
            // already in the outbox remains the record that it happened.
            escalation = null,
        )
    }

    /** Maker: propose opening the protected account. Never the officer who recorded the notice. */
    fun proposeOpening(by: String): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.READY) {
            "protected-account request $id cannot be proposed from $status"
        }
        require(by.isNotBlank()) { "maker identity is required" }
        if (by == courtNotice?.recordedBy) throw SameMakerCheckerException(id, "the maker recorded the court notice")
        return copy(status = ProtectedAccountRequestStatus.PENDING_APPROVAL, proposedBy = by)
    }

    /** Checker: refuse the proposal with a reason; the request returns to READY for a new proposal. */
    fun reject(by: String, reason: String, at: Instant): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.PENDING_APPROVAL) {
            "protected-account request $id cannot be rejected from $status"
        }
        require(reason.isNotBlank()) { "rejection reason is required" }
        fourEyesViolation(by)?.let { throw SameMakerCheckerException(id, it) }
        return copy(
            status = ProtectedAccountRequestStatus.READY,
            proposedBy = null,
            lastRejection = Rejection(by, reason, at),
        )
    }

    /**
     * Checker: approve the opening. Re-validates everything that can have changed since the
     * proposal: four-eyes, and — when [requireVerifiedNotice] — that the court notice was matched
     * to a genuine inbound data-box message. Moves to OPENING; the account is opened next.
     */
    fun approveOpening(by: String, requireVerifiedNotice: Boolean): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.PENDING_APPROVAL) {
            "protected-account request $id cannot be approved from $status"
        }
        fourEyesViolation(by)?.let { throw SameMakerCheckerException(id, it) }
        val notice = checkNotNull(courtNotice)
        if (requireVerifiedNotice && notice.verification != NoticeVerification.VERIFIED) {
            throw CourtNoticeUnverifiedException(id)
        }
        return copy(status = ProtectedAccountRequestStatus.OPENING, approvedBy = by)
    }

    /**
     * The new account is open. [otherProtectedAccountId] is another protected account the debtor
     * already holds here — it never blocks; the duplicate is recorded with its discovery time.
     */
    fun completeOpening(
        accountId: UUID,
        on: LocalDate,
        otherProtectedAccountId: UUID?,
        at: Instant,
    ): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.OPENING) {
            "protected-account request $id cannot complete opening from $status"
        }
        return copy(
            status = ProtectedAccountRequestStatus.ESTABLISHED,
            accountId = accountId,
            establishedOn = on,
            duplicateOfAccountId = otherProtectedAccountId,
            duplicateDiscoveredAt = otherProtectedAccountId?.let { at },
            courtsNotifyBy = otherProtectedAccountId?.let { on.plusDays(COURT_NOTIFICATION_DAYS) },
        )
    }

    /** The debtor withdraws (keyed in by an officer). Not once the account is being opened. */
    fun withdraw(by: String, reason: String, at: Instant): ProtectedAccountRequest {
        check(status in WITHDRAWABLE) { "protected-account request $id cannot be withdrawn from $status" }
        require(reason.isNotBlank()) { "withdrawal reason is required" }
        return copy(status = ProtectedAccountRequestStatus.WITHDRAWN, withdrawal = Withdrawal(by, reason, at))
    }

    /** Escalate once when past the relevant due date and still not established. */
    fun escalateIfOverdue(today: LocalDate, at: Instant): ProtectedAccountRequest? {
        if (escalation != null) return null
        val reason = when (status) {
            ProtectedAccountRequestStatus.ESTABLISHED, ProtectedAccountRequestStatus.WITHDRAWN -> return null
            ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE ->
                if (today.isAfter(dueBy)) EscalationReason.COURT_NOTICE_MISSING else return null
            ProtectedAccountRequestStatus.READY,
            ProtectedAccountRequestStatus.PENDING_APPROVAL,
            ProtectedAccountRequestStatus.OPENING,
            -> if (today.isAfter(operationalDueBy)) EscalationReason.ESTABLISHMENT_OVERDUE else return null
        }
        return copy(escalation = ProtectedAccountEscalation(reason, at))
    }

    private fun fourEyesViolation(by: String): String? = when (by) {
        proposedBy -> "the approver proposed the opening"
        courtNotice?.recordedBy -> "the approver recorded the court notice"
        else -> null
    }

    companion object {
        /** §304c(1): five working days from the request. */
        const val ESTABLISHMENT_WORKING_DAYS = 5

        /** §304c(1): courts are notified of another protected account within seven days. */
        const val COURT_NOTIFICATION_DAYS = 7L

        private val WITHDRAWABLE = setOf(
            ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE,
            ProtectedAccountRequestStatus.READY,
            ProtectedAccountRequestStatus.PENDING_APPROVAL,
        )

        fun dueBy(requestedOn: LocalDate, calendar: BusinessCalendar): LocalDate =
            calendar.addBusinessDays(requestedOn, ESTABLISHMENT_WORKING_DAYS)

        fun open(
            id: UUID,
            form: DebtorRequestForm,
            courtNotice: CourtNotice?,
            calendar: BusinessCalendar,
            at: Instant,
        ): ProtectedAccountRequest {
            val due = dueBy(form.requestedOn, calendar)
            return ProtectedAccountRequest(
                id = id,
                partyId = form.partyId,
                debtorLegalName = form.debtorLegalName,
                declaredNoOtherProtectedAccount = form.declaredNoOtherProtectedAccount,
                requestedOn = form.requestedOn,
                dueBy = due,
                operationalDueBy = courtNotice?.let { operationalDueBy(due, it, calendar) } ?: due,
                status = if (courtNotice == null) {
                    ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE
                } else {
                    ProtectedAccountRequestStatus.READY
                },
                courtNotice = courtNotice,
                createdAt = at,
            )
        }

        private fun operationalDueBy(due: LocalDate, notice: CourtNotice, calendar: BusinessCalendar): LocalDate {
            val afterNotice = calendar.addBusinessDays(notice.receivedOn, 1)
            return if (afterNotice.isAfter(due)) afterNotice else due
        }
    }
}

enum class ProtectedAccountRequestStatus { AWAITING_COURT_NOTICE, READY, PENDING_APPROVAL, OPENING, ESTABLISHED, WITHDRAWN }

/** The debtor's §304c(1) request as keyed in from the signed form. */
data class DebtorRequestForm(
    val partyId: UUID,
    val debtorLegalName: String,
    /** The debtor's declaration that no other protected account exists at any bank. */
    val declaredNoOtherProtectedAccount: Boolean,
    val requestedOn: LocalDate,
) {
    init {
        require(debtorLegalName.isNotBlank()) { "debtorLegalName is required" }
        require(declaredNoOtherProtectedAccount) {
            "the debtor's declaration of no other protected account is required (§304c(1))"
        }
    }
}

enum class EscalationReason { COURT_NOTICE_MISSING, ESTABLISHMENT_OVERDUE }

enum class NoticeVerification { VERIFIED, UNVERIFIED }

data class ProtectedAccountEscalation(val reason: EscalationReason, val at: Instant)

data class Rejection(val by: String, val reason: String, val at: Instant)

data class Withdrawal(val by: String, val reason: String, val at: Instant)

/** Four-eyes refused: the same identity holds two of recorder / maker / checker. */
class SameMakerCheckerException(id: UUID, why: String) :
    IllegalStateException("protected-account request $id: four-eyes refused, $why")

/** The court notice has not been matched to a genuine inbound message; opening is refused. */
class CourtNoticeUnverifiedException(id: UUID) :
    IllegalStateException(
        "protected-account request $id: court notice is not verified against the inbound message store",
    )

/**
 * The court's §304d(3) notice that makes the bank's duty arise. It tells the bank the payer's
 * account and the debtor's enforced account; it designates no protected account.
 */
data class CourtNotice(
    val reference: String,
    val receivedOn: LocalDate,
    /** The payer's account (IBAN or Czech account number) named in the notice. */
    val payerAccount: String,
    /** The debtor's account under enforcement named in the notice (may be at another bank). */
    val enforcedAccount: String,
    /** Who keyed the notice in; never the proposing officer or the approver. */
    val recordedBy: String,
    /** The inbound data-box message the notice was taken from. */
    val sourceMessageId: String,
    val verification: NoticeVerification,
) {
    init {
        listOf(
            "reference" to reference,
            "payerAccount" to payerAccount,
            "enforcedAccount" to enforcedAccount,
            "recordedBy" to recordedBy,
            "sourceMessageId" to sourceMessageId,
        ).forEach { (field, value) ->
            require(value.isNotBlank()) { "court notice $field is required" }
            require(value.length <= MAX_FIELD) { "court notice $field exceeds $MAX_FIELD characters" }
        }
    }

    private companion object {
        const val MAX_FIELD = 128
    }
}
