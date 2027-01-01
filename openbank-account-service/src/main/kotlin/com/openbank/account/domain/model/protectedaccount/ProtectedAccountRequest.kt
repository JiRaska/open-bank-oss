// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.protectedaccount

import com.openbank.libs.domain.calendar.BusinessCalendar
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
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
 * - **Identity** — two steps are by the same person when the username OR the token `sub` matches
 *   ([StaffActor], [subjects]). A step recorded without a `sub` cannot support an approval or a
 *   confirmation. It can still be refused (reject, decline), and the step then taken again; the
 *   notice and the re-designation call are re-recorded with the same facts.
 * - **No dead ends** — an approver may reject a proposal (back to READY for a new proposal).
 * - **Withdrawal is four-eyes too** — one identity records the debtor's signed withdrawal (with
 *   its document reference), a different one confirms or declines it; neither may be the
 *   proposer or the notice recorder. While pending the request cannot progress, and the sweep
 *   still escalates it.
 * - **Re-designation (§304c(4))** — on an ESTABLISHED request a legal officer records the bank's
 *   call on the debtor to designate a new enforced account; the deadline is frozen with its
 *   provenance. One identity records the debtor's signed designation, a different one (never the
 *   caller nor the recorder) confirms it; only then does [enforcedAccountId] switch. A rejection
 *   returns the cycle to REQUESTED with the deadline unchanged. Escalated once when overdue.
 */
// TooManyFunctions: each function is one statutory transition of this single aggregate; the rules
// must stay together so the four-eyes invariants are checked in one place.
@Suppress("TooManyFunctions")
data class ProtectedAccountRequest(
    val id: UUID,
    val partyId: UUID,
    val debtorLegalName: String,
    /** §304c(4): the debtor-named enforced account at this bank, if any (see [DebtorRequestForm]). */
    val enforcedAccountId: UUID? = null,
    /** The debtor's §304c(1) declaration that no other protected account exists. */
    val declaredNoOtherProtectedAccount: Boolean,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    val status: ProtectedAccountRequestStatus,
    val courtNotice: CourtNotice?,
    val createdAt: Instant,
    /** Authenticated staff member who filed the request; null only on pre-V45 historical rows. */
    val requestedBy: String? = null,
    val proposedBy: String? = null,
    val approvedBy: String? = null,
    /** Exact legal-evidence snapshot approved for this opening; never part of the historical notice. */
    val approvalEvidenceVersion: String? = null,
    val lastRejection: Rejection? = null,
    /** A withdrawal recorded by one identity and not yet confirmed by a second one. */
    val pendingWithdrawal: WithdrawalRequest? = null,
    val withdrawal: Withdrawal? = null,
    /**
     * The account the opening use case returned, persisted BEFORE completion. A resumed opening
     * completes from this stored id only — it never trusts a second idempotent replay.
     */
    val openedAccountId: UUID? = null,
    val accountId: UUID? = null,
    val establishedOn: LocalDate? = null,
    val duplicateOfAccountId: UUID? = null,
    val duplicateDiscoveredAt: Instant? = null,
    val courtsNotifyBy: LocalDate? = null,
    val escalation: ProtectedAccountEscalation? = null,
    /** §304c(4): the current re-designation cycle of the enforced account, if any. */
    val redesignation: Redesignation? = null,
    /** Token `sub` of the people behind the usernames above; compared, never shown. */
    val subjects: StaffSubjects = StaffSubjects(),
    /** Optimistic-lock version, carried through so a stale write fails instead of overwriting. */
    val version: Long = 0,
) {
    val courtNoticeLate: Boolean get() = courtNotice != null && courtNotice.receivedOn.isAfter(dueBy)

    val establishedLate: Boolean get() = establishedOn != null && establishedOn.isAfter(dueBy)

    /** [recorder] is the person [CourtNotice.recordedBy] names. */
    fun receiveCourtNotice(
        notice: CourtNotice,
        recorder: StaffActor,
        calendar: BusinessCalendar,
    ): ProtectedAccountRequest {
        val recorded = subjects.copy(noticeRecorder = recorder.subject)
        if (verificationRetry(notice, recorder)) {
            // The attestation keeps the name it was given under, also when the account was renamed since.
            return copy(courtNotice = notice.copy(recordedBy = checkNotNull(courtNotice).recordedBy))
        }
        if (recorderIdentified(notice)) {
            return copy(
                courtNotice = notice,
                subjects = recorded.copy(supersededNoticeRecorder = courtNotice?.recordedBy),
            )
        }
        check(status == ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE) {
            "court notice already recorded for protected-account request $id"
        }
        return copy(
            status = ProtectedAccountRequestStatus.READY,
            courtNotice = notice,
            subjects = recorded,
            operationalDueBy = operationalDueBy(dueBy, notice, calendar),
            // A COURT_NOTICE_MISSING escalation is resolved by the notice; the escalation event
            // already in the outbox remains the record that it happened.
            escalation = null,
        )
    }

    /** The recorder repeats the same notice after its source message became verifiable. */
    private fun verificationRetry(notice: CourtNotice, recorder: StaffActor): Boolean =
        status == ProtectedAccountRequestStatus.READY &&
            courtNotice?.verification == NoticeVerification.UNVERIFIED &&
            notice.verification == NoticeVerification.VERIFIED &&
            notice == courtNotice.copy(recordedBy = notice.recordedBy, verification = notice.verification) &&
            subjects.noticeRecorder == recorder.subject

    /**
     * The same facts recorded again because the first recorder's `sub` is unknown. The verification is the
     * current one, also when it is worse: approval requires a verified notice and checks it again.
     */
    private fun recorderIdentified(notice: CourtNotice): Boolean = status == ProtectedAccountRequestStatus.READY &&
        subjects.noticeRecorder == null &&
        pendingWithdrawal == null &&
        courtNotice?.copy(recordedBy = notice.recordedBy, verification = notice.verification) == notice

    /** Maker: propose opening the protected account. Never the officer who recorded the notice. */
    fun proposeOpening(by: StaffActor): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.READY) {
            "protected-account request $id cannot be proposed from $status"
        }
        check(pendingWithdrawal == null) { "protected-account request $id has a pending withdrawal" }
        requireOther(by, noticeSteps("the maker recorded the court notice"), completes = true)
        return copy(
            status = ProtectedAccountRequestStatus.PENDING_APPROVAL,
            proposedBy = by.username,
            subjects = subjects.copy(proposer = by.subject),
        )
    }

    /**
     * Checker: refuse the proposal with a reason; the request returns to READY for a new proposal.
     * Also the way out of an interrupted opening whose approver has no recorded `sub`: nobody can
     * resume it, so every step is taken again. An account it already opened stays with the request.
     */
    fun reject(by: StaffActor, reason: String, at: Instant): ProtectedAccountRequest {
        val unresumable = status == ProtectedAccountRequestStatus.OPENING && subjects.approver == null
        check(status == ProtectedAccountRequestStatus.PENDING_APPROVAL || unresumable) {
            "protected-account request $id cannot be rejected from $status"
        }
        require(reason.isNotBlank()) { "rejection reason is required" }
        requireOther(by, openingSteps(), completes = false)
        return copy(
            status = ProtectedAccountRequestStatus.READY,
            proposedBy = null,
            approvedBy = null,
            approvalEvidenceVersion = null,
            subjects = subjects.copy(proposer = null, approver = null),
            lastRejection = Rejection(by.username, reason, at),
        )
    }

    /**
     * Checker: approve the opening against a fresh legal-evidence result. Re-validates everything
     * that can have changed since the proposal: four-eyes, the court notice and — when verification
     * is required — the nonblank opaque version of its exact reviewed evidence snapshot.
     */
    fun approveOpening(
        by: StaffActor,
        requireVerifiedNotice: Boolean,
        evidenceVersion: String?,
    ): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.PENDING_APPROVAL) {
            "protected-account request $id cannot be approved from $status"
        }
        check(pendingWithdrawal == null) { "protected-account request $id has a pending withdrawal" }
        requireOther(by, openingSteps(), completes = true)
        val notice = checkNotNull(courtNotice)
        if (requireVerifiedNotice &&
            (notice.verification != NoticeVerification.VERIFIED || evidenceVersion.isNullOrBlank())
        ) {
            throw CourtNoticeUnverifiedException(id)
        }
        return copy(
            status = ProtectedAccountRequestStatus.OPENING,
            approvedBy = by.username,
            subjects = subjects.copy(approver = by.subject),
            approvalEvidenceVersion = evidenceVersion?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * Whether [actor] approved this opening and may resume or replay it. This GRANTS, so only the
     * `sub` decides: a username is not enough.
     */
    fun approvedBy(actor: StaffActor): Boolean = subjects.approver == actor.subject

    /** Persist the account the opening use case returned, before completing. */
    fun recordOpenedAccount(accountId: UUID): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.OPENING) {
            "protected-account request $id cannot record an opened account from $status"
        }
        check(openedAccountId == null || openedAccountId == accountId) {
            "protected-account request $id already opened account $openedAccountId"
        }
        return copy(openedAccountId = accountId)
    }

    /**
     * Complete on the stored [openedAccountId]. [otherProtectedAccountId] is another protected
     * account the debtor already holds here — it never blocks; the duplicate is recorded with its
     * discovery time.
     */
    fun completeOpening(on: LocalDate, otherProtectedAccountId: UUID?, at: Instant): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.OPENING) {
            "protected-account request $id cannot complete opening from $status"
        }
        val opened = checkNotNull(openedAccountId) { "protected-account request $id has no opened account" }
        return copy(
            status = ProtectedAccountRequestStatus.ESTABLISHED,
            accountId = opened,
            establishedOn = on,
            duplicateOfAccountId = otherProtectedAccountId,
            duplicateDiscoveredAt = otherProtectedAccountId?.let { at },
            courtsNotifyBy = otherProtectedAccountId?.let { on.plusDays(COURT_NOTIFICATION_DAYS) },
        )
    }

    /**
     * Record the debtor's signed withdrawal. Not by the proposer or the notice recorder — the
     * people with a stake in the request's outcome cannot also end it.
     */
    fun requestWithdrawal(
        by: StaffActor,
        reason: String,
        documentReference: String,
        at: Instant,
    ): ProtectedAccountRequest {
        check(status in WITHDRAWABLE) { "protected-account request $id cannot be withdrawn from $status" }
        check(pendingWithdrawal == null) { "protected-account request $id already has a pending withdrawal" }
        require(reason.isNotBlank()) { "withdrawal reason is required" }
        require(documentReference.isNotBlank()) { "the debtor's signed withdrawal document reference is required" }
        requireOther(by, withdrawalSteps(), completes = true)
        return copy(
            pendingWithdrawal = WithdrawalRequest(by.username, reason, documentReference, at),
            subjects = subjects.copy(withdrawalRequester = by.subject),
        )
    }

    /** A second identity confirms the withdrawal; the request ends. */
    fun confirmWithdrawal(by: StaffActor, at: Instant): ProtectedAccountRequest {
        val pending = checkNotNull(pendingWithdrawal) { "protected-account request $id has no pending withdrawal" }
        check(status in WITHDRAWABLE) { "protected-account request $id cannot be withdrawn from $status" }
        requireOther(by, withdrawalSteps(pending), completes = true)
        return copy(
            status = ProtectedAccountRequestStatus.WITHDRAWN,
            pendingWithdrawal = null,
            withdrawal = Withdrawal(pending.by, by.username, pending.reason, pending.documentReference, at),
            subjects = subjects.copy(withdrawalConfirmer = by.subject),
        )
    }

    /** A second identity declines the withdrawal (e.g. the signed document does not check out). */
    fun declineWithdrawal(by: StaffActor): ProtectedAccountRequest {
        val pending = checkNotNull(pendingWithdrawal) { "protected-account request $id has no pending withdrawal" }
        requireOther(by, withdrawalSteps(pending), completes = false)
        return copy(pendingWithdrawal = null, subjects = subjects.copy(withdrawalRequester = null))
    }

    /**
     * §304c(4) maker step 1: record the bank's call on the debtor to designate a new enforced
     * account. Repeating an open call whose caller's `sub` was never recorded only names the
     * caller; the letter, its date and the frozen deadline stay.
     */
    fun requestRedesignation(
        by: StaffActor,
        letterReference: String,
        requestedOn: LocalDate,
        deadline: RedesignationDeadline,
        at: Instant,
    ): ProtectedAccountRequest {
        check(status == ProtectedAccountRequestStatus.ESTABLISHED) {
            "protected-account request $id cannot start a re-designation from $status"
        }
        val called = subjects.copy(
            redesignationRequester = by.subject,
            designationRecorder = null,
            redesignationConfirmer = null,
            supersededRedesignationRequester = null,
        )
        val unnamed = redesignation?.takeIf {
            it.status == RedesignationStatus.REQUESTED &&
                subjects.redesignationRequester == null &&
                it.letterReference == letterReference &&
                it.requestedOn == requestedOn
        }
        if (unnamed != null) {
            return copy(
                redesignation = unnamed.copy(requestedBy = by.username),
                subjects = called.copy(supersededRedesignationRequester = unnamed.requestedBy),
            )
        }
        check(redesignation?.open != true) { "protected-account request $id already has an open re-designation" }
        return copy(
            subjects = called,
            redesignation = Redesignation(
                status = RedesignationStatus.REQUESTED,
                requestedBy = by.username,
                requestedOn = requestedOn,
                letterReference = letterReference,
                dueBy = deadline.dueBy,
                deadlineBasis = deadline.basis,
                requestedAt = at,
            ),
        )
    }

    /**
     * Maker: record the debtor's signed designation. [accountId] must already be validated by the
     * caller as the debtor's own open account at this bank; the domain refuses the protected
     * account itself and the account that is already enforced.
     */
    fun recordDesignation(
        accountId: UUID,
        by: StaffActor,
        documentReference: String,
        at: Instant,
    ): ProtectedAccountRequest {
        val cycle = openRedesignation(RedesignationStatus.REQUESTED)
        require(accountId != this.accountId) { "the protected account cannot be designated as the enforced account" }
        require(accountId != enforcedAccountId) { "the designated account is already the enforced account" }
        return copy(
            redesignation = cycle.copy(
                status = RedesignationStatus.DESIGNATED,
                designation = Designation(accountId, by.username, documentReference, at),
            ),
            subjects = subjects.copy(designationRecorder = by.subject),
        )
    }

    /** Checker: confirm the designation; the enforced account switches. Never the caller or the recorder. */
    fun confirmRedesignation(by: StaffActor, on: LocalDate, at: Instant): ProtectedAccountRequest {
        val cycle = openRedesignation(RedesignationStatus.DESIGNATED)
        val designation = checkNotNull(cycle.designation)
        requireOther(by, redesignationSteps(cycle), completes = true)
        return copy(
            subjects = subjects.copy(redesignationConfirmer = by.subject),
            enforcedAccountId = designation.accountId,
            redesignation = cycle.copy(
                status = RedesignationStatus.COMPLETED,
                designation = null,
                completion = RedesignationCompletion(designation, by.username, enforcedAccountId, on, at),
            ),
        )
    }

    /** Checker: reject the recorded designation; the cycle returns to REQUESTED, deadline unchanged. */
    fun rejectDesignation(by: StaffActor, reason: String, at: Instant): ProtectedAccountRequest {
        val cycle = openRedesignation(RedesignationStatus.DESIGNATED)
        require(reason.isNotBlank()) { "rejection reason is required" }
        require(reason.codePointCount(0, reason.length) <= MAX_REDESIGNATION_REJECTION_REASON) {
            "rejection reason exceeds $MAX_REDESIGNATION_REJECTION_REASON characters"
        }
        requireOther(by, redesignationSteps(cycle), completes = false)
        return copy(
            subjects = subjects.copy(designationRecorder = null),
            redesignation = cycle.copy(
                status = RedesignationStatus.REQUESTED,
                designation = null,
                lastRejection = Rejection(by.username, reason, at),
            ),
        )
    }

    /** Escalate an open re-designation once when [today] is past its deadline. */
    fun escalateRedesignationIfOverdue(today: LocalDate, at: Instant): ProtectedAccountRequest? {
        val cycle = redesignation ?: return null
        if (!cycle.open || cycle.escalatedAt != null || !today.isAfter(cycle.dueBy)) return null
        return copy(redesignation = cycle.copy(escalatedAt = at))
    }

    private fun openRedesignation(expected: RedesignationStatus): Redesignation {
        val cycle = checkNotNull(redesignation) { "protected-account request $id has no re-designation" }
        check(cycle.status == expected) {
            "protected-account request $id re-designation is ${cycle.status}, expected $expected"
        }
        return cycle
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

    companion object {
        /** §304c(1): five working days from the request. */
        const val ESTABLISHMENT_WORKING_DAYS = 5

        /** §304c(1): courts are notified of another protected account within seven days. */
        const val COURT_NOTIFICATION_DAYS = 7L

        private const val MAX_REDESIGNATION_REJECTION_REASON = 500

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
            requestedBy: StaffActor,
        ): ProtectedAccountRequest {
            val due = dueBy(form.requestedOn, calendar)
            return ProtectedAccountRequest(
                id = id,
                partyId = form.partyId,
                debtorLegalName = form.debtorLegalName,
                enforcedAccountId = form.enforcedAccountId,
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
                requestedBy = requestedBy.username,
                // Whoever files the request together with the notice is the notice's recorder.
                subjects = StaffSubjects(noticeRecorder = courtNotice?.let { requestedBy.subject }),
            )
        }

        private fun operationalDueBy(due: LocalDate, notice: CourtNotice, calendar: BusinessCalendar): LocalDate {
            val afterNotice = calendar.addBusinessDays(notice.receivedOn, 1)
            return if (afterNotice.isAfter(due)) afterNotice else due
        }
    }
}

/**
 * Refuses [actor] when they took one of [steps]. When the action [completes] a two-person rule it
 * also refuses a step whose `sub` is unknown; refusing or declining stays possible on such a step.
 */
private fun ProtectedAccountRequest.requireOther(actor: StaffActor, steps: List<EarlierStep>, completes: Boolean) {
    steps.firstOrNull { it.takenBy(actor) }?.let { throw SameMakerCheckerException(id, it.why) }
    if (completes && steps.any { it.unidentified }) {
        throw SameMakerCheckerException(id, "an earlier step was recorded without a token subject")
    }
}

private fun ProtectedAccountRequest.noticeSteps(why: String) = listOf(
    EarlierStep(courtNotice?.recordedBy, subjects.noticeRecorder, why),
    EarlierStep(subjects.supersededNoticeRecorder, null, why, superseded = true),
)

private fun ProtectedAccountRequest.openingSteps() = listOf(
    EarlierStep(proposedBy, subjects.proposer, "the approver proposed the opening"),
) + noticeSteps("the approver recorded the court notice")

private fun ProtectedAccountRequest.withdrawalSteps(pending: WithdrawalRequest? = null) = listOf(
    EarlierStep(pending?.by, subjects.withdrawalRequester, "the confirmer recorded the withdrawal"),
    EarlierStep(proposedBy, subjects.proposer, "the proposer cannot withdraw the request"),
) + noticeSteps("the court-notice recorder cannot withdraw the request")

private fun ProtectedAccountRequest.redesignationSteps(cycle: Redesignation) = listOf(
    EarlierStep(
        cycle.designation?.by,
        subjects.designationRecorder,
        "the confirmer recorded the designation",
    ),
    EarlierStep(
        cycle.requestedBy,
        subjects.redesignationRequester,
        "the confirmer issued the re-designation call",
    ),
    EarlierStep(
        subjects.supersededRedesignationRequester,
        null,
        "the confirmer issued the re-designation call",
        superseded = true,
    ),
)

enum class ProtectedAccountRequestStatus {
    AWAITING_COURT_NOTICE,
    READY,
    PENDING_APPROVAL,
    OPENING,
    ESTABLISHED,
    WITHDRAWN,
}

/** The debtor's §304c(1) request as keyed in from the signed form. */
data class DebtorRequestForm(
    val partyId: UUID,
    val debtorLegalName: String,
    /** The debtor's declaration that no other protected account exists at any bank. */
    val declaredNoOtherProtectedAccount: Boolean,
    val requestedOn: LocalDate,
    /**
     * §304c(4): the debtor's account at THIS bank that is under enforcement and that the debtor
     * names as the source. Required when the debtor holds several accounts here; validated as the
     * debtor's own by the service.
     */
    val enforcedAccountId: UUID? = null,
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

data class WithdrawalRequest(val by: String, val reason: String, val documentReference: String, val at: Instant)

data class Withdrawal(
    val requestedBy: String,
    val confirmedBy: String,
    val reason: String,
    val documentReference: String,
    val at: Instant,
)

enum class ProtectedAccountErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    FOUR_EYES_SAME_IDENTITY(ErrorCategory.FORBIDDEN, "Different staff identities are required"),
    COURT_NOTICE_UNVERIFIED(ErrorCategory.CONFLICT, "Court notice is unverified"),
    PROTECTED_ACCOUNT_PRODUCT_NOT_UNIQUE(
        ErrorCategory.CONFLICT,
        "Exactly one published protected-account offering is required",
    ),
    PRODUCT_CATALOG_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "The product catalog is temporarily unavailable"),
    ;

    override val code: String get() = name
}

/** Four-eyes refused: the same identity holds two of recorder / maker / checker. */
class SameMakerCheckerException(id: UUID, why: String) :
    AccessDenied(
        clientMessage = "recorder, proposer and approver must be different identities",
        errorCode = ProtectedAccountErrorCode.FOUR_EYES_SAME_IDENTITY,
        internalDetail = "protected-account request $id: four-eyes refused, $why",
    )

/** The court notice has not been matched to a genuine inbound message; opening is refused. */
class CourtNoticeUnverifiedException(id: UUID) :
    Conflict(
        clientMessage = "court notice is not verified against the inbound message store",
        errorCode = ProtectedAccountErrorCode.COURT_NOTICE_UNVERIFIED,
        internalDetail = "protected-account request $id has an unverified court notice",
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
