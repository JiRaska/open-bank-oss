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

    private fun open(on: String, courtNotice: CourtNotice? = null, requestedBy: String = "frontline-operator") =
        ProtectedAccountRequest.open(
            UUID.randomUUID(),
            DebtorRequestForm(party, "Jan Dlužník", true, LocalDate.parse(on)),
            courtNotice,
            cz,
            at,
            requestedBy,
        )

    private fun pending() = open("2026-11-30", notice()).proposeOpening("officer-a")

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
        assertThat(open("2026-12-01").requestedBy).isEqualTo("frontline-operator")
        assertThatThrownBy { open("2026-12-01", requestedBy = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("requesting staff identity")
    }

    @Test
    fun `a request without the court notice is held and cannot be proposed`() {
        val held = open("2026-11-30")
        assertThat(held.status).isEqualTo(ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE)
        assertThatThrownBy { held.proposeOpening("officer-a") }.isInstanceOf(IllegalStateException::class.java)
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
        val ready = held.receiveCourtNotice(notice("2026-12-11"), cz)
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
            cz,
        )

        assertThat(recovered.courtNotice?.verification).isEqualTo(NoticeVerification.VERIFIED)
        assertThat(recovered.operationalDueBy).isEqualTo(ready.operationalDueBy)
        assertThatThrownBy {
            ready.receiveCourtNotice(original.copy(reference = "different"), cz)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            recovered.receiveCourtNotice(original.copy(verification = NoticeVerification.VERIFIED), cz)
        }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `three identities - the recorder cannot propose, the maker or recorder cannot approve or reject`() {
        assertThatThrownBy { open("2026-11-30", notice()).proposeOpening("intake-c") }
            .isInstanceOf(SameMakerCheckerException::class.java)
        listOf("officer-a", "intake-c").forEach { who ->
            assertThatThrownBy { pending().approveOpening(who, requireVerifiedNotice = false, evidenceVersion = null) }
                .isInstanceOf(SameMakerCheckerException::class.java)
            assertThatThrownBy { pending().reject(who, "no", at) }.isInstanceOf(SameMakerCheckerException::class.java)
        }
    }

    @Test
    fun `an unverified notice cannot be approved when verification is required`() {
        val unverified = open(
            "2026-11-30",
            notice(verification = NoticeVerification.UNVERIFIED),
        ).proposeOpening("officer-a")
        assertThatThrownBy {
            unverified.approveOpening("approver-b", requireVerifiedNotice = true, evidenceVersion = evidenceVersion)
        }
            .isInstanceOf(CourtNoticeUnverifiedException::class.java)
        assertThat(
            unverified.approveOpening("approver-b", requireVerifiedNotice = false, evidenceVersion = null).status,
        )
            .isEqualTo(ProtectedAccountRequestStatus.OPENING)
        assertThat(
            pending().approveOpening(
                "approver-b",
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
                pending().approveOpening("approver-b", requireVerifiedNotice = true, evidenceVersion = version)
            }.isInstanceOf(CourtNoticeUnverifiedException::class.java)
        }
        val approved = pending().approveOpening(
            "approver-b",
            requireVerifiedNotice = true,
            evidenceVersion = evidenceVersion,
        )
        assertThat(approved.approvalEvidenceVersion).isEqualTo(evidenceVersion)
    }

    @Test
    fun `a rejected proposal returns to READY and can be proposed again`() {
        val rejected = pending().reject("approver-b", "debtor identity unclear", at)
        assertThat(rejected.status).isEqualTo(ProtectedAccountRequestStatus.READY)
        assertThat(rejected.proposedBy).isNull()
        assertThat(rejected.lastRejection?.reason).isEqualTo("debtor identity unclear")
        assertThat(
            rejected.proposeOpening("officer-d").status,
        ).isEqualTo(ProtectedAccountRequestStatus.PENDING_APPROVAL)
        assertThatThrownBy {
            pending().reject("approver-b", " ", at)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `withdrawal needs the signed document and a second identity, never the proposer or recorder`() {
        val held = open("2026-11-30")
        assertThatThrownBy {
            held.requestWithdrawal("officer-a", "r", " ", at)
        }.isInstanceOf(IllegalArgumentException::class.java)
        val pendingW = held.requestWithdrawal("officer-a", "debtor withdrew", "doc-7", at)
        assertThat(pendingW.status).isEqualTo(ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE)
        assertThatThrownBy {
            pendingW.confirmWithdrawal("officer-a", at)
        }.isInstanceOf(SameMakerCheckerException::class.java)
        val done = pendingW.confirmWithdrawal("approver-b", at)
        assertThat(done.status).isEqualTo(ProtectedAccountRequestStatus.WITHDRAWN)
        assertThat(done.withdrawal?.documentReference).isEqualTo("doc-7")
        assertThat(done.escalateIfOverdue(LocalDate.parse("2027-01-30"), at)).isNull()

        // proposer and notice recorder cannot request or confirm
        assertThatThrownBy { pending().requestWithdrawal("officer-a", "r", "d", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThatThrownBy { pending().requestWithdrawal("intake-c", "r", "d", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val w = pending().requestWithdrawal("intake-z", "r", "d", at)
        assertThatThrownBy { w.confirmWithdrawal("officer-a", at) }.isInstanceOf(SameMakerCheckerException::class.java)
    }

    @Test
    fun `a pending withdrawal freezes progress, still escalates, and can be declined`() {
        val w = pending().requestWithdrawal("intake-z", "r", "d", at)
        assertThatThrownBy {
            w.approveOpening("approver-b", true, evidenceVersion)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(w.escalateIfOverdue(LocalDate.parse("2026-12-08"), at)?.escalation?.reason)
            .isEqualTo(EscalationReason.ESTABLISHMENT_OVERDUE)
        val declined = w.declineWithdrawal("approver-b")
        assertThat(declined.pendingWithdrawal).isNull()
        assertThat(
            declined.approveOpening("approver-b", true, evidenceVersion).status,
        ).isEqualTo(ProtectedAccountRequestStatus.OPENING)
        val opening = pending().approveOpening("approver-b", true, evidenceVersion)
        assertThatThrownBy {
            opening.requestWithdrawal("intake-z", "r", "d", at)
        }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `completion uses only the stored opened account, which cannot be replaced`() {
        val opening = pending().approveOpening("approver-b", true, evidenceVersion)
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
        val done = pending().approveOpening("approver-b", true, evidenceVersion).recordOpenedAccount(account)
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
        val done = pending().approveOpening("approver-b", true, evidenceVersion).recordOpenedAccount(UUID.randomUUID())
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
}
