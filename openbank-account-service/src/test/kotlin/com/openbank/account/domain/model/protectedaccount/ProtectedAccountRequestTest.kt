// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.protectedaccount

import com.openbank.libs.domain.calendar.BusinessCalendar
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class ProtectedAccountRequestTest {
    private val cz = BusinessCalendar.certis()
    private val party = UUID.randomUUID()
    private val at = Instant.parse("2026-12-01T09:00:00Z")
    private val evidenceVersion = "v1:${"0".repeat(64)}"

    private fun by(username: String, subject: String = "sub-$username") = StaffActor(username, subject)

    private fun notice(
        received: String = "2026-12-01",
        verification: NoticeVerification = NoticeVerification.VERIFIED,
    ) = CourtNotice(
        "12 EXE 345/2026",
        LocalDate.parse(received),
        "123/0100",
        "456/0300",
        "intake-c",
        "dm-1",
        verification,
    )

    private fun open(on: String, courtNotice: CourtNotice? = null, requestedBy: String = "intake-c") =
        ProtectedAccountRequest.open(
            UUID.randomUUID(),
            DebtorRequestForm(party, "Jan Dlužník", true, LocalDate.parse(on)),
            courtNotice,
            cz,
            at,
            by(requestedBy),
        )

    private fun pending() = open("2026-11-30", notice()).proposeOpening(by("officer-a"))

    @Test
    fun `deadline is five working days from the request and skips Czech public holidays`() {
        // Tue 2026-12-22 + 5 working days: 23, 28, 29, 30, 31 (24-26 Dec are holidays, 27 Sunday).
        assertThat(open("2026-12-22").dueBy).isEqualTo(LocalDate.parse("2026-12-31"))
        assertThat(open("2026-11-30").dueBy).isEqualTo(LocalDate.parse("2026-12-07"))
    }

    @Test
    fun `a weekend-only calendar would give a different deadline - the holiday set is load-bearing`() {
        val naive = ProtectedAccountRequest.dueBy(LocalDate.parse("2026-12-22"), BusinessCalendar.weekendOnly())
        assertThat(naive).isNotEqualTo(open("2026-12-22").dueBy)
    }

    @Test
    fun `the debtor's declaration of no other protected account is required`() {
        assertThatThrownBy { DebtorRequestForm(party, "Jan", false, LocalDate.parse("2026-12-01")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `filing permanently records the authenticated staff identity`() {
        assertThat(open("2026-12-01", requestedBy = "frontline-operator").requestedBy)
            .isEqualTo("frontline-operator")
        assertThatThrownBy { open("2026-12-01", requestedBy = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("staff username")
    }

    @Test
    fun `a request without the court notice is held and cannot be proposed`() {
        val held = open("2026-11-30")
        assertThat(held.status).isEqualTo(ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE)
        assertThatThrownBy { held.proposeOpening(by("officer-a")) }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a held request escalates once the statutory deadline passes, not before`() {
        val held = open("2026-11-30")
        assertThat(held.escalateIfOverdue(LocalDate.parse("2026-12-07"), at)).isNull()
        val escalated = held.escalateIfOverdue(LocalDate.parse("2026-12-08"), at)
        assertThat(escalated?.escalation?.reason).isEqualTo(EscalationReason.COURT_NOTICE_MISSING)
        assertThat(escalated!!.escalateIfOverdue(LocalDate.parse("2026-12-09"), at)).isNull()
    }

    @Test
    fun `a late court notice keeps the statutory deadline and sets a next-working-day operational one`() {
        val held = open("2026-11-30").escalateIfOverdue(LocalDate.parse("2026-12-08"), at)!!
        val ready = held.receiveCourtNotice(notice("2026-12-11"), by("intake-c"), cz)
        assertThat(ready.dueBy).isEqualTo(LocalDate.parse("2026-12-07"))
        assertThat(ready.operationalDueBy).isEqualTo(LocalDate.parse("2026-12-14"))
        assertThat(ready.courtNoticeLate).isTrue()
        assertThat(ready.escalation).isNull()
        assertThat(ready.escalateIfOverdue(LocalDate.parse("2026-12-14"), at)).isNull()
        assertThat(ready.escalateIfOverdue(LocalDate.parse("2026-12-15"), at)?.escalation?.reason)
            .isEqualTo(EscalationReason.ESTABLISHMENT_OVERDUE)
    }

    @Test
    fun `the same unverified notice can be verified later without rewriting its attestation`() {
        val original = notice(verification = NoticeVerification.UNVERIFIED)
        val ready = open("2026-11-30", original)
        val recovered = ready.receiveCourtNotice(
            original.copy(verification = NoticeVerification.VERIFIED),
            by("intake-c"),
            cz,
        )

        assertThat(recovered.courtNotice?.verification).isEqualTo(NoticeVerification.VERIFIED)
        assertThat(recovered.operationalDueBy).isEqualTo(ready.operationalDueBy)
        assertThatThrownBy {
            ready.receiveCourtNotice(original.copy(reference = "different"), by("intake-c"), cz)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            recovered.receiveCourtNotice(original.copy(verification = NoticeVerification.VERIFIED), by("intake-c"), cz)
        }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `three identities - the recorder cannot propose, the maker or recorder cannot approve or reject`() {
        assertThatThrownBy { open("2026-11-30", notice()).proposeOpening(by("intake-c")) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        listOf("officer-a", "intake-c").forEach { who ->
            assertThatThrownBy { pending().approveOpening(by(who), false, evidenceVersion = null) }
                .isInstanceOf(SameMakerCheckerException::class.java)
            assertThatThrownBy { pending().reject(by(who), "no", at) }
                .isInstanceOf(SameMakerCheckerException::class.java)
        }
    }

    @Test
    fun `an unverified notice cannot be approved when verification is required`() {
        val unverified = open(
            "2026-11-30",
            notice(verification = NoticeVerification.UNVERIFIED),
        ).proposeOpening(by("officer-a"))
        assertThatThrownBy {
            unverified.approveOpening(by("approver-b"), requireVerifiedNotice = true, evidenceVersion = evidenceVersion)
        }
            .isInstanceOf(CourtNoticeUnverifiedException::class.java)
        assertThat(
            unverified.approveOpening(by("approver-b"), requireVerifiedNotice = false, evidenceVersion = null).status,
        )
            .isEqualTo(ProtectedAccountRequestStatus.OPENING)
        assertThat(
            pending().approveOpening(
                by("approver-b"),
                requireVerifiedNotice = true,
                evidenceVersion = evidenceVersion,
            ).status,
        )
            .isEqualTo(ProtectedAccountRequestStatus.OPENING)
    }

    @Test
    fun `verified approval requires and stores the exact evidence version`() {
        listOf(null, "", " ").forEach { version ->
            assertThatThrownBy {
                pending().approveOpening(by("approver-b"), requireVerifiedNotice = true, evidenceVersion = version)
            }.isInstanceOf(CourtNoticeUnverifiedException::class.java)
        }
        val approved = pending().approveOpening(
            by("approver-b"),
            requireVerifiedNotice = true,
            evidenceVersion = evidenceVersion,
        )
        assertThat(approved.approvalEvidenceVersion).isEqualTo(evidenceVersion)
    }

    @Test
    fun `a rejected proposal returns to READY and can be proposed again`() {
        val rejected = pending().reject(by("approver-b"), "debtor identity unclear", at)
        assertThat(rejected.status).isEqualTo(ProtectedAccountRequestStatus.READY)
        assertThat(rejected.proposedBy).isNull()
        assertThat(rejected.lastRejection?.reason).isEqualTo("debtor identity unclear")
        assertThat(
            rejected.proposeOpening(by("officer-d")).status,
        ).isEqualTo(ProtectedAccountRequestStatus.PENDING_APPROVAL)
        assertThatThrownBy {
            pending().reject(by("approver-b"), " ", at)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `withdrawal needs the signed document and a second identity, never the proposer or recorder`() {
        val held = open("2026-11-30")
        assertThatThrownBy {
            held.requestWithdrawal(by("officer-a"), "r", " ", at)
        }.isInstanceOf(IllegalArgumentException::class.java)
        val pendingW = held.requestWithdrawal(by("officer-a"), "debtor withdrew", "doc-7", at)
        assertThat(pendingW.status).isEqualTo(ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE)
        assertThatThrownBy {
            pendingW.confirmWithdrawal(by("officer-a"), at)
        }.isInstanceOf(SameMakerCheckerException::class.java)
        val done = pendingW.confirmWithdrawal(by("approver-b"), at)
        assertThat(done.status).isEqualTo(ProtectedAccountRequestStatus.WITHDRAWN)
        assertThat(done.withdrawal?.documentReference).isEqualTo("doc-7")
        assertThat(done.escalateIfOverdue(LocalDate.parse("2027-01-30"), at)).isNull()

        // proposer and notice recorder cannot request or confirm
        assertThatThrownBy { pending().requestWithdrawal(by("officer-a"), "r", "d", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThatThrownBy { pending().requestWithdrawal(by("intake-c"), "r", "d", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val w = pending().requestWithdrawal(by("intake-z"), "r", "d", at)
        assertThatThrownBy { w.confirmWithdrawal(by("officer-a"), at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
    }

    @Test
    fun `a pending withdrawal freezes progress, still escalates, and can be declined`() {
        val w = pending().requestWithdrawal(by("intake-z"), "r", "d", at)
        assertThatThrownBy {
            w.approveOpening(by("approver-b"), true, evidenceVersion)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(w.escalateIfOverdue(LocalDate.parse("2026-12-08"), at)?.escalation?.reason)
            .isEqualTo(EscalationReason.ESTABLISHMENT_OVERDUE)
        val declined = w.declineWithdrawal(by("approver-b"))
        assertThat(declined.pendingWithdrawal).isNull()
        assertThat(
            declined.approveOpening(by("approver-b"), true, evidenceVersion).status,
        ).isEqualTo(ProtectedAccountRequestStatus.OPENING)
        val opening = pending().approveOpening(by("approver-b"), true, evidenceVersion)
        assertThatThrownBy {
            opening.requestWithdrawal(by("intake-z"), "r", "d", at)
        }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `an opening whose approver has no subject returns to READY and keeps the account it opened`() {
        val account = UUID.randomUUID()
        val opening = pending().approveOpening(by("approver-b"), true, evidenceVersion).recordOpenedAccount(account)
        assertThatThrownBy { opening.reject(by("approver-e"), "again", at) }
            .isInstanceOf(IllegalStateException::class.java)

        val unidentified = opening.copy(subjects = StaffSubjects())
        listOf("officer-a", "intake-c").forEach { who ->
            assertThatThrownBy { unidentified.reject(by(who), "again", at) }
                .isInstanceOf(SameMakerCheckerException::class.java)
        }
        val ready = unidentified.reject(by("approver-e"), "again", at)
        assertThat(ready.status).isEqualTo(ProtectedAccountRequestStatus.READY)
        assertThat(listOf(ready.proposedBy, ready.approvedBy, ready.approvalEvidenceVersion)).containsOnlyNulls()
        assertThat(ready.openedAccountId).isEqualTo(account)

        val again = ready.receiveCourtNotice(notice(), by("intake-c"), cz).proposeOpening(by("officer-a"))
        assertThat(again.approveOpening(by("approver-b"), true, evidenceVersion).openedAccountId).isEqualTo(account)
    }

    @Test
    fun `who first recorded a notice stays excluded after someone else records it again`() {
        val legacy = open("2026-11-30", notice()).copy(subjects = StaffSubjects())
        val again = legacy.receiveCourtNotice(notice().copy(recordedBy = "intake-new"), by("intake-new"), cz)
        assertThat(again.courtNotice?.recordedBy).isEqualTo("intake-new")

        assertThatThrownBy { again.proposeOpening(by("intake-c")) }.isInstanceOf(SameMakerCheckerException::class.java)
        assertThatThrownBy { again.requestWithdrawal(by("intake-c"), "r", "d", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val proposed = again.proposeOpening(by("officer-a"))
        assertThatThrownBy { proposed.approveOpening(by("intake-c"), true, evidenceVersion) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThat(proposed.approveOpening(by("approver-b"), true, evidenceVersion).status)
            .isEqualTo(ProtectedAccountRequestStatus.OPENING)
    }

    @Test
    fun `a renamed recorder can still verify the notice, which keeps the name it was recorded under`() {
        val original = notice(verification = NoticeVerification.UNVERIFIED)
        val verified = original.copy(recordedBy = "intake-new", verification = NoticeVerification.VERIFIED)

        val recovered = open("2026-11-30", original)
            .receiveCourtNotice(verified, by("intake-c").copy(username = "intake-new"), cz)

        assertThat(recovered.courtNotice?.verification).isEqualTo(NoticeVerification.VERIFIED)
        assertThat(recovered.courtNotice?.recordedBy).isEqualTo("intake-c")
    }

    @Test
    fun `completion uses only the stored opened account, which cannot be replaced`() {
        val opening = pending().approveOpening(by("approver-b"), true, evidenceVersion)
        assertThatThrownBy { opening.completeOpening(LocalDate.parse("2026-12-02"), null, at) }
            .isInstanceOf(IllegalStateException::class.java)
        val first = UUID.randomUUID()
        val recorded = opening.recordOpenedAccount(first)
        assertThatThrownBy {
            recorded.recordOpenedAccount(UUID.randomUUID())
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(recorded.completeOpening(LocalDate.parse("2026-12-02"), null, at).accountId).isEqualTo(first)
    }

    @Test
    fun `another protected account never blocks - courts are told within seven days of discovery`() {
        val other = UUID.randomUUID()
        val account = UUID.randomUUID()
        val discovered = Instant.parse("2026-12-02T10:00:00Z")
        val done = pending().approveOpening(by("approver-b"), true, evidenceVersion).recordOpenedAccount(account)
            .completeOpening(LocalDate.parse("2026-12-02"), other, discovered)
        assertThat(done.status).isEqualTo(ProtectedAccountRequestStatus.ESTABLISHED)
        assertThat(done.accountId).isEqualTo(account)
        assertThat(done.duplicateOfAccountId).isEqualTo(other)
        assertThat(done.duplicateDiscoveredAt).isEqualTo(discovered)
        assertThat(done.courtsNotifyBy).isEqualTo(LocalDate.parse("2026-12-09"))
        assertThat(done.establishedLate).isFalse()
    }

    @Test
    fun `opening after the deadline is flagged late, and only an approved request can complete`() {
        val done = pending().approveOpening(by("approver-b"), true, evidenceVersion)
            .recordOpenedAccount(UUID.randomUUID())
            .completeOpening(LocalDate.parse("2026-12-08"), null, at)
        assertThat(done.establishedLate).isTrue()
        assertThat(done.courtsNotifyBy).isNull()
        assertThatThrownBy { pending().completeOpening(LocalDate.parse("2026-12-02"), null, at) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a court notice needs its payer, enforced account, recorder and source message`() {
        assertThatThrownBy {
            CourtNotice("r", LocalDate.parse("2026-12-01"), " ", "e", "i", "m", NoticeVerification.VERIFIED)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            CourtNotice("r", LocalDate.parse("2026-12-01"), "p", "e", "i", "", NoticeVerification.VERIFIED)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the token subject decides after a rename, and a former username is refused to its next holder`() {
        // The recorder, renamed since, is still the recorder.
        assertThatThrownBy { open("2026-11-30", notice()).proposeOpening(by("renamed", "sub-intake-c")) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        listOf(
            by("renamed", "sub-officer-a"),
            by("renamed", "sub-intake-c"),
            by("officer-a", "sub-new-holder"),
            by("intake-c", "sub-new-holder"),
        ).forEach { who ->
            assertThatThrownBy { pending().approveOpening(who, true, evidenceVersion) }
                .describedAs("$who approves").isInstanceOf(SameMakerCheckerException::class.java)
            assertThatThrownBy { pending().reject(who, "no", at) }
                .describedAs("$who rejects").isInstanceOf(SameMakerCheckerException::class.java)
            assertThatThrownBy { pending().requestWithdrawal(who, "r", "d", at) }
                .describedAs("$who withdraws").isInstanceOf(SameMakerCheckerException::class.java)
        }
        val withdrawal = pending().requestWithdrawal(by("intake-z"), "r", "d", at)
        listOf(by("renamed", "sub-intake-z"), by("intake-z", "sub-new-holder")).forEach { who ->
            assertThatThrownBy { withdrawal.confirmWithdrawal(who, at) }
                .describedAs("$who confirms").isInstanceOf(SameMakerCheckerException::class.java)
            assertThatThrownBy { withdrawal.declineWithdrawal(who) }
                .describedAs("$who declines").isInstanceOf(SameMakerCheckerException::class.java)
        }
    }

    @Test
    fun `a step without a subject supports no approval, and can be rejected and taken again`() {
        val legacy = pending().run { copy(subjects = subjects.copy(proposer = null)) }
        assertThatThrownBy { legacy.approveOpening(by("approver-b"), true, evidenceVersion) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val unnamedNotice = pending().run { copy(subjects = subjects.copy(noticeRecorder = null)) }
        assertThatThrownBy { unnamedNotice.approveOpening(by("approver-b"), true, evidenceVersion) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThatThrownBy { legacy.requestWithdrawal(by("intake-z"), "r", "d", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val again = legacy.reject(by("approver-b"), "propose again", at).proposeOpening(by("officer-a"))
        assertThat(again.approveOpening(by("approver-b"), true, evidenceVersion).status)
            .isEqualTo(ProtectedAccountRequestStatus.OPENING)

        val withdrawal = open("2026-11-30").requestWithdrawal(by("intake-z"), "r", "d", at)
            .run { copy(subjects = subjects.copy(withdrawalRequester = null)) }
        assertThatThrownBy { withdrawal.confirmWithdrawal(by("approver-b"), at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val repeated = withdrawal.declineWithdrawal(by("approver-b"))
            .requestWithdrawal(by("intake-z"), "r", "d", at)
        assertThat(repeated.confirmWithdrawal(by("approver-b"), at).status)
            .isEqualTo(ProtectedAccountRequestStatus.WITHDRAWN)
    }

    @Test
    fun `a notice without its recorder's subject is recorded again with the same facts and the current verification`() {
        val legacy = open("2026-11-30", notice()).run { copy(subjects = subjects.copy(noticeRecorder = null)) }
        assertThatThrownBy { legacy.proposeOpening(by("officer-a")) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val second = notice().copy(recordedBy = "intake-d")
        assertThatThrownBy { legacy.receiveCourtNotice(second.copy(reference = "other"), by("intake-d"), cz) }
            .isInstanceOf(IllegalStateException::class.java)
        val withdrawing = legacy.copy(pendingWithdrawal = WithdrawalRequest("intake-z", "r", "d", at))
        assertThatThrownBy { withdrawing.receiveCourtNotice(second, by("intake-d"), cz) }
            .isInstanceOf(IllegalStateException::class.java)
        // Evidence that no longer verifies: withdrawal is open again, approval is not.
        val unverified = legacy.receiveCourtNotice(
            second.copy(verification = NoticeVerification.UNVERIFIED),
            by("intake-d"),
            cz,
        )
        assertThat(unverified.requestWithdrawal(by("intake-z"), "r", "d", at).pendingWithdrawal).isNotNull()
        assertThatThrownBy {
            unverified.proposeOpening(by("officer-a")).approveOpening(by("approver-b"), true, evidenceVersion)
        }.isInstanceOf(CourtNoticeUnverifiedException::class.java)
        val named = legacy.receiveCourtNotice(second, by("intake-d"), cz)
        assertThat(named.courtNotice?.recordedBy).isEqualTo("intake-d")
        assertThat(named.operationalDueBy).isEqualTo(legacy.operationalDueBy)
        assertThat(named.proposeOpening(by("officer-a")).status)
            .isEqualTo(ProtectedAccountRequestStatus.PENDING_APPROVAL)
        // An identified recorder is never replaced.
        assertThatThrownBy { open("2026-11-30", notice()).receiveCourtNotice(second, by("intake-d"), cz) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a rejected or declined step leaves nothing behind and the new one is judged by its own person`() {
        // The same with and without the earlier person's subject.
        listOf("sub-officer-a", null).forEach { earlier ->
            val proposed = pending().run { copy(subjects = subjects.copy(proposer = earlier)) }
            val rejected = proposed.reject(by("approver-b"), "no", at)
            assertThat(rejected.copy(lastRejection = null))
                .describedAs("$earlier").isEqualTo(open("2026-11-30", notice()).copy(id = rejected.id))
            val again = rejected.proposeOpening(by("officer-n"))
            assertThatThrownBy { again.approveOpening(by("officer-n"), true, evidenceVersion) }
                .isInstanceOf(SameMakerCheckerException::class.java)
            assertThat(again.approveOpening(by("officer-a"), true, evidenceVersion).approvedBy).isEqualTo("officer-a")
        }
        listOf("sub-intake-z", null).forEach { earlier ->
            val ready = open("2026-11-30", notice())
            val declined = ready.requestWithdrawal(by("intake-z"), "r", "d", at)
                .run { copy(subjects = subjects.copy(withdrawalRequester = earlier)) }
                .declineWithdrawal(by("approver-b"))
            assertThat(declined).describedAs("$earlier").isEqualTo(ready)
            val again = declined.requestWithdrawal(by("intake-n"), "r2", "d2", at)
            assertThatThrownBy { again.confirmWithdrawal(by("intake-n"), at) }
                .isInstanceOf(SameMakerCheckerException::class.java)
            assertThat(again.confirmWithdrawal(by("intake-z"), at).withdrawal?.requestedBy).isEqualTo("intake-n")
        }
    }

    @Test
    fun `the same withdrawal recorded again belongs to whoever recorded it`() {
        val again = open("2026-11-30", notice()).requestWithdrawal(by("intake-z"), "r", "d", at)
            .declineWithdrawal(by("approver-b"))
            .requestWithdrawal(by("intake-n"), "r", "d", at)
        assertThatThrownBy { again.confirmWithdrawal(by("intake-n"), at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThat(again.confirmWithdrawal(by("intake-z"), at).withdrawal)
            .isEqualTo(Withdrawal("intake-n", "intake-z", "r", "d", at))
    }

    @Test
    fun `the account of a rejected interrupted opening needs a new proposal and a new approval by two people`() {
        val stuck =
            pending().approveOpening(by("approver-b"), true, evidenceVersion).recordOpenedAccount(UUID.randomUUID())
                .run { copy(subjects = subjects.copy(approver = null)) }
        val again = stuck.reject(by("approver-x"), "approver has no subject", at).proposeOpening(by("officer-n"))
        assertThat(again.openedAccountId).isEqualTo(stuck.openedAccountId)
        listOf("officer-n", "intake-c").forEach { who ->
            assertThatThrownBy { again.approveOpening(by(who), true, evidenceVersion) }
                .describedAs(who).isInstanceOf(SameMakerCheckerException::class.java)
        }
        assertThat(again.approveOpening(by("officer-a"), true, evidenceVersion).status)
            .isEqualTo(ProtectedAccountRequestStatus.OPENING)
    }

    @Test
    fun `the filer is one of the three identities only when they file together with the notice`() {
        val filed = open("2026-11-30", requestedBy = "filer").receiveCourtNotice(notice(), by("intake-c"), cz)
        val opening = filed.proposeOpening(by("officer-a")).approveOpening(by("filer"), true, evidenceVersion)
        assertThat(listOf(opening.requestedBy, opening.approvedBy)).containsOnly("filer")

        val own = open("2026-11-30", notice().copy(recordedBy = "filer"), requestedBy = "filer")
        assertThatThrownBy { own.proposeOpening(by("officer-a")).approveOpening(by("filer"), true, evidenceVersion) }
            .isInstanceOf(SameMakerCheckerException::class.java)
    }

    @Test
    fun `only the approver's subject resumes an opening`() {
        val opening = pending().approveOpening(by("approver-b"), true, evidenceVersion)
        assertThat(opening.approvedBy(by("approver-b"))).isTrue()
        assertThat(opening.approvedBy(by("renamed", "sub-approver-b"))).isTrue()
        assertThat(opening.approvedBy(by("approver-b", "sub-new-holder"))).isFalse()
        val legacy = opening.copy(subjects = opening.subjects.copy(approver = null))
        assertThat(legacy.approvedBy(by("approver-b"))).isFalse()
    }
}
