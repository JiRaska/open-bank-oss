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
    private val notice = CourtNotice("12 EXE 345/2026", LocalDate.parse("2026-12-01"), null, "intake-c", "msg-1")
    private val eligible = EstablishmentFacts(exists = true, partyId = party, closed = false, underEnforcement = false)

    private fun open(on: String, courtNotice: CourtNotice? = null) =
        ProtectedAccountRequest.open(UUID.randomUUID(), party, LocalDate.parse(on), courtNotice, cz, at)

    @Test
    fun `deadline is five working days from the request and skips Czech public holidays`() {
        // Tue 2026-12-22 + 5 working days: 23, 28, 29, 30, 31 (24-26 Dec are holidays, 27 Sunday).
        assertThat(open("2026-12-22").dueBy).isEqualTo(LocalDate.parse("2026-12-31"))
        // A plain week: Mon 2026-11-30 -> Mon 2026-12-07.
        assertThat(open("2026-11-30").dueBy).isEqualTo(LocalDate.parse("2026-12-07"))
    }

    @Test
    fun `a weekend-only calendar would give a different deadline - the holiday set is load-bearing`() {
        val naive = ProtectedAccountRequest.dueBy(LocalDate.parse("2026-12-22"), BusinessCalendar.weekendOnly())
        assertThat(naive).isNotEqualTo(open("2026-12-22").dueBy)
    }

    @Test
    fun `a request without the court notice is held and cannot be established`() {
        val held = open("2026-11-30")
        assertThat(held.status).isEqualTo(ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE)
        assertThatThrownBy { held.proposeEstablishment(UUID.randomUUID(), "officer-a") }
            .isInstanceOf(IllegalStateException::class.java)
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
        val ready = held.receiveCourtNotice(
            CourtNotice("ref", LocalDate.parse("2026-12-11"), null, "intake-c", "msg-2"),
            cz,
        )
        assertThat(ready.dueBy).isEqualTo(LocalDate.parse("2026-12-07"))
        assertThat(ready.operationalDueBy).isEqualTo(LocalDate.parse("2026-12-14"))
        assertThat(ready.courtNoticeLate).isTrue()
        assertThat(ready.escalation).isNull()
        assertThat(ready.escalateIfOverdue(LocalDate.parse("2026-12-14"), at)).isNull()
        assertThat(ready.escalateIfOverdue(LocalDate.parse("2026-12-15"), at)?.escalation?.reason)
            .isEqualTo(EscalationReason.ESTABLISHMENT_OVERDUE)
    }

    @Test
    fun `an on-time notice leaves the operational deadline at the statutory one`() {
        val ready = open("2026-11-30", notice)
        assertThat(ready.status).isEqualTo(ProtectedAccountRequestStatus.READY)
        assertThat(ready.operationalDueBy).isEqualTo(ready.dueBy)
        assertThat(ready.courtNoticeLate).isFalse()
    }

    @Test
    fun `another protected account does not block establishment - courts are notified within seven days`() {
        val other = UUID.randomUUID()
        val account = UUID.randomUUID()
        val done = open("2026-11-30", notice).proposeEstablishment(account, "officer-a")
            .approveEstablishment("approver-b", LocalDate.parse("2026-12-02"), other, eligible)
        assertThat(done.status).isEqualTo(ProtectedAccountRequestStatus.ESTABLISHED)
        assertThat(done.duplicateOfAccountId).isEqualTo(other)
        assertThat(done.courtsNotifyBy).isEqualTo(LocalDate.parse("2026-12-09"))
        assertThat(done.establishedLate).isFalse()
    }

    @Test
    fun `establishment after the deadline is flagged late`() {
        val done = open("2026-11-30", notice).proposeEstablishment(UUID.randomUUID(), "officer-a")
            .approveEstablishment("approver-b", LocalDate.parse("2026-12-08"), null, eligible)
        assertThat(done.establishedLate).isTrue()
        assertThat(done.courtsNotifyBy).isNull()
        assertThat(done.escalateIfOverdue(LocalDate.parse("2026-12-30"), at)).isNull()
    }

    @Test
    fun `the proposer can never approve their own designation`() {
        val pending = open("2026-11-30", notice).proposeEstablishment(UUID.randomUUID(), "officer-a")
        assertThat(pending.status).isEqualTo(ProtectedAccountRequestStatus.PENDING_APPROVAL)
        assertThatThrownBy { pending.approveEstablishment("officer-a", LocalDate.parse("2026-12-02"), null, eligible) }
            .isInstanceOf(SameMakerCheckerException::class.java)
    }

    @Test
    fun `an unproposed request cannot be approved`() {
        assertThatThrownBy {
            open("2026-11-30", notice).approveEstablishment("b", LocalDate.parse("2026-12-02"), null, eligible)
        }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a pending approval past its due date escalates as establishment overdue`() {
        val pending = open("2026-11-30", notice).proposeEstablishment(UUID.randomUUID(), "officer-a")
        assertThat(pending.escalateIfOverdue(LocalDate.parse("2026-12-08"), at)?.escalation?.reason)
            .isEqualTo(EscalationReason.ESTABLISHMENT_OVERDUE)
    }

    @Test
    fun `the officer who recorded the court notice can neither propose nor approve`() {
        assertThatThrownBy { open("2026-11-30", notice).proposeEstablishment(UUID.randomUUID(), "intake-c") }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val pending = open("2026-11-30", notice).proposeEstablishment(UUID.randomUUID(), "officer-a")
        assertThatThrownBy { pending.approveEstablishment("intake-c", LocalDate.parse("2026-12-02"), null, eligible) }
            .isInstanceOf(SameMakerCheckerException::class.java)
    }

    @Test
    fun `approval re-checks the account - enforcement after the proposal refuses unless designated`() {
        val account = UUID.randomUUID()
        val restricted = eligible.copy(underEnforcement = true)
        val pending = open("2026-11-30", notice).proposeEstablishment(account, "officer-a")
        assertThatThrownBy {
            pending.approveEstablishment("approver-b", LocalDate.parse("2026-12-02"), null, restricted)
        }
            .isInstanceOf(ProposedAccountIneligibleException::class.java)
        assertThatThrownBy {
            pending.approveEstablishment(
                "approver-b",
                LocalDate.parse("2026-12-02"),
                null,
                eligible.copy(closed = true),
            )
        }.isInstanceOf(ProposedAccountIneligibleException::class.java)
        assertThatThrownBy {
            pending.approveEstablishment(
                "approver-b",
                LocalDate.parse("2026-12-02"),
                null,
                eligible.copy(partyId = UUID.randomUUID()),
            )
        }.isInstanceOf(ProposedAccountIneligibleException::class.java)

        val designated = open(
            "2026-11-30",
            notice.copy(designatedAccountId = account),
        ).proposeEstablishment(account, "officer-a")
        val done = designated.approveEstablishment("approver-b", LocalDate.parse("2026-12-02"), null, restricted)
        assertThat(done.enforcementExceptionApplied).isTrue()
        assertThat(
            designated.approveEstablishment(
                "approver-b",
                LocalDate.parse("2026-12-02"),
                null,
                eligible,
            ).enforcementExceptionApplied,
        ).isFalse()
    }

    @Test
    fun `a court notice without its source message or recorder is rejected`() {
        assertThatThrownBy { CourtNotice("r", LocalDate.parse("2026-12-01"), null, "intake-c", " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { CourtNotice("r", LocalDate.parse("2026-12-01"), null, "", "m") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a blank court reference is rejected`() {
        assertThatThrownBy { CourtNotice(" ", LocalDate.parse("2026-12-01"), null, "intake-c", "msg-3") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
