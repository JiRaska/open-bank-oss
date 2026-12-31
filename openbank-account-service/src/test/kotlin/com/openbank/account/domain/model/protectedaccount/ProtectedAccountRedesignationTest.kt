// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.protectedaccount

import com.openbank.account.application.port.out.overdueOn
import com.openbank.account.infrastructure.legal.RedesignationDeadlineAdapter
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class ProtectedAccountRedesignationTest {
    private val at = Instant.parse("2026-12-01T09:00:00Z")
    private val protectedAccount = UUID.randomUUID()
    private val oldSource = UUID.randomUUID()
    private val newSource = UUID.randomUUID()
    private val deadline = RedesignationDeadline(LocalDate.parse("2026-12-15"), "test")

    private fun by(username: String, subject: String = "sub-$username") = StaffActor(username, subject)

    private fun established() = ProtectedAccountRequest(
        id = UUID.randomUUID(),
        partyId = UUID.randomUUID(),
        debtorLegalName = "Jan Dlužník",
        enforcedAccountId = oldSource,
        declaredNoOtherProtectedAccount = true,
        requestedOn = LocalDate.parse("2026-11-20"),
        dueBy = LocalDate.parse("2026-11-27"),
        operationalDueBy = LocalDate.parse("2026-11-27"),
        status = ProtectedAccountRequestStatus.ESTABLISHED,
        courtNotice = null,
        createdAt = at,
        proposedBy = "officer-a",
        approvedBy = "approver-a",
        openedAccountId = protectedAccount,
        accountId = protectedAccount,
        establishedOn = LocalDate.parse("2026-11-26"),
    )

    private fun called() = established()
        .requestRedesignation(by("officer-b"), "LTR-1", LocalDate.parse("2026-12-01"), deadline, at)

    private fun designated() = called().recordDesignation(newSource, by("intake-c"), "SIGNED-7", at)

    @Test
    fun `full cycle - call, designate, confirm by a third identity switches the enforced account`() {
        val done = designated().confirmRedesignation(by("approver-d"), LocalDate.parse("2026-12-10"), at)
        assertThat(done.enforcedAccountId).isEqualTo(newSource)
        val cycle = checkNotNull(done.redesignation)
        assertThat(cycle.status).isEqualTo(RedesignationStatus.COMPLETED)
        assertThat(cycle.completion?.previousEnforcedAccountId).isEqualTo(oldSource)
        assertThat(cycle.completion?.designation?.by).isEqualTo("intake-c")
        assertThat(cycle.designation).isNull()
    }

    @Test
    fun `the confirmer can be neither the designation recorder nor the caller`() {
        assertThatThrownBy { designated().confirmRedesignation(by("intake-c"), LocalDate.parse("2026-12-10"), at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThatThrownBy { designated().confirmRedesignation(by("officer-b"), LocalDate.parse("2026-12-10"), at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThatThrownBy { designated().rejectDesignation(by("intake-c"), "no", at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
    }

    @Test
    fun `a rejection returns the call to REQUESTED with the deadline unchanged and the source untouched`() {
        val rejected = designated().rejectDesignation(by("approver-d"), "signature does not match", at)
        assertThat(rejected.enforcedAccountId).isEqualTo(oldSource)
        assertThat(rejected.redesignation?.status).isEqualTo(RedesignationStatus.REQUESTED)
        assertThat(rejected.redesignation?.dueBy).isEqualTo(deadline.dueBy)
        assertThat(rejected.redesignation?.lastRejection?.reason).isEqualTo("signature does not match")
        assertThat(rejected.redesignation?.designation).isNull()
    }

    @Test
    fun `only an established request can be called, and only one open call at a time`() {
        assertThatThrownBy {
            established().copy(status = ProtectedAccountRequestStatus.OPENING, accountId = null, establishedOn = null)
                .requestRedesignation(by("officer-b"), "LTR-1", LocalDate.parse("2026-12-01"), deadline, at)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            called().requestRedesignation(by("officer-b"), "LTR-2", LocalDate.parse("2026-12-02"), deadline, at)
        }.isInstanceOf(IllegalStateException::class.java)
        val done = designated().confirmRedesignation(by("approver-d"), LocalDate.parse("2026-12-10"), at)
        val next = done.requestRedesignation(
            by("officer-b"),
            "LTR-2",
            LocalDate.parse("2026-12-11"),
            deadline.copy(dueBy = LocalDate.parse("2026-12-25")),
            at,
        )
        assertThat(next.redesignation?.status).isEqualTo(RedesignationStatus.REQUESTED)
        assertThat(next.enforcedAccountId).isEqualTo(newSource)
    }

    @Test
    fun `the protected account itself or the current source cannot be designated`() {
        assertThatThrownBy { called().recordDesignation(protectedAccount, by("intake-c"), "S", at) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { called().recordDesignation(oldSource, by("intake-c"), "S", at) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { called().recordDesignation(newSource, by("intake-c"), " ", at) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `confirm and reject need a pending designation`() {
        assertThatThrownBy { called().confirmRedesignation(by("approver-d"), LocalDate.parse("2026-12-10"), at) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { established().rejectDesignation(by("approver-d"), "x", at) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `escalates once, only after the deadline, only while open`() {
        assertThat(called().escalateRedesignationIfOverdue(LocalDate.parse("2026-12-15"), at)).isNull()
        val escalated = checkNotNull(called().escalateRedesignationIfOverdue(LocalDate.parse("2026-12-16"), at))
        assertThat(escalated.redesignation?.escalatedAt).isEqualTo(at)
        assertThat(escalated.escalateRedesignationIfOverdue(LocalDate.parse("2026-12-20"), at)).isNull()
        assertThat(designated().escalateRedesignationIfOverdue(LocalDate.parse("2026-12-16"), at)).isNotNull()
        val done = designated().confirmRedesignation(by("approver-d"), LocalDate.parse("2026-12-20"), at)
        assertThat(done.escalateRedesignationIfOverdue(LocalDate.parse("2026-12-30"), at)).isNull()
        assertThat(established().escalateRedesignationIfOverdue(LocalDate.parse("2026-12-30"), at)).isNull()
    }

    @Test
    fun `work-list overdue covers an open re-designation past its deadline but not a completed one`() {
        assertThat(called().overdueOn(LocalDate.parse("2026-12-15"))).isFalse()
        assertThat(called().overdueOn(LocalDate.parse("2026-12-16"))).isTrue()
        val done = designated().confirmRedesignation(by("approver-d"), LocalDate.parse("2026-12-20"), at)
        assertThat(done.overdueOn(LocalDate.parse("2026-12-30"))).isFalse()
    }

    @Test
    fun `default deadline is 14 calendar days via the shared evaluator, provenance says configuration`() {
        val d = RedesignationDeadlineAdapter("calendar-days-after", 14).dueBy(LocalDate.parse("2026-12-01"))
        assertThat(d.dueBy).isEqualTo(LocalDate.parse("2026-12-15"))
        assertThat(d.basis).contains("s.304c(4)").contains("source=config").contains("verification=unverified")
    }

    @Test
    fun `working-day reading binds the CZ statutory calendar and skips Christmas`() {
        // Tue 2026-12-22 + 14 working days skips 24-26 Dec and 1 Jan.
        val d = RedesignationDeadlineAdapter("working-days-after", 14).dueBy(LocalDate.parse("2026-12-22"))
        assertThat(d.dueBy).isEqualTo(LocalDate.parse("2027-01-14"))
        assertThat(d.basis).contains("CZ-STATUTORY")
    }

    @Test
    fun `an unsupported rule fails at construction, never guessing a date`() {
        assertThatThrownBy { RedesignationDeadlineAdapter("fortnight-ish", 14) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { RedesignationDeadlineAdapter("calendar-days-after", 0) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `the token subject decides after a rename, and a former username is refused to its next holder`() {
        listOf(
            by("renamed", "sub-intake-c"),
            by("renamed", "sub-officer-b"),
            by("intake-c", "sub-new-holder"),
            by("officer-b", "sub-new-holder"),
        ).forEach { who ->
            assertThatThrownBy { designated().confirmRedesignation(who, LocalDate.parse("2026-12-10"), at) }
                .describedAs("$who confirms").isInstanceOf(SameMakerCheckerException::class.java)
            assertThatThrownBy { designated().rejectDesignation(who, "no", at) }
                .describedAs("$who rejects").isInstanceOf(SameMakerCheckerException::class.java)
        }
    }

    @Test
    fun `a call or designation without a subject supports no confirmation and is recorded again`() {
        val on = LocalDate.parse("2026-12-10")
        val calledOn = LocalDate.parse("2026-12-01")
        val legacy = designated().copy(subjects = StaffSubjects())
        assertThatThrownBy { legacy.confirmRedesignation(by("approver-d"), on, at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val open = legacy.rejectDesignation(by("approver-d"), "record again", at)
        val halfNamed = open.recordDesignation(newSource, by("intake-c"), "SIGNED-7", at)
        assertThatThrownBy { halfNamed.confirmRedesignation(by("approver-d"), on, at) }
            .isInstanceOf(SameMakerCheckerException::class.java)

        val later = deadline.copy(dueBy = LocalDate.parse("2026-12-31"))
        assertThatThrownBy { open.requestRedesignation(by("officer-e"), "LTR-2", calledOn, later, at) }
            .isInstanceOf(IllegalStateException::class.java)
        val named = open.requestRedesignation(by("officer-e"), "LTR-1", calledOn, later, at)
        assertThat(named.redesignation?.requestedBy).isEqualTo("officer-e")
        assertThat(named.redesignation?.dueBy).isEqualTo(deadline.dueBy)
        val ready = named.recordDesignation(newSource, by("intake-c"), "SIGNED-7", at)
        // Who issued the call first stays excluded, by username.
        assertThatThrownBy { ready.confirmRedesignation(by("officer-b"), on, at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        assertThat(ready.confirmRedesignation(by("approver-d"), on, at).enforcedAccountId).isEqualTo(newSource)
    }

    @Test
    fun `a rejected designation leaves nothing behind and the new one is judged by its own recorder`() {
        listOf("sub-intake-c", null).forEach { earlier ->
            val rejected = designated().run { copy(subjects = subjects.copy(designationRecorder = earlier)) }
                .rejectDesignation(by("approver-d"), "unsigned", at)
            assertThat(rejected.redesignation?.designation).describedAs("$earlier").isNull()
            assertThat(rejected.subjects.designationRecorder).isNull()
            val again = rejected.recordDesignation(newSource, by("intake-n"), "SIGNED-8", at)
            val on = LocalDate.parse("2026-12-10")
            // The call was not taken again, so its caller stays excluded beside the new recorder.
            listOf("intake-n", "officer-b").forEach { who ->
                assertThatThrownBy { again.confirmRedesignation(by(who), on, at) }
                    .describedAs(who).isInstanceOf(SameMakerCheckerException::class.java)
            }
            val done = again.confirmRedesignation(by("intake-c"), on, at)
            assertThat(done.redesignation?.completion?.designation?.documentReference).isEqualTo("SIGNED-8")
        }
    }

    @Test
    fun `the same designation recorded again belongs to whoever recorded it`() {
        val on = LocalDate.parse("2026-12-10")
        val again = designated().rejectDesignation(by("approver-d"), "unsigned", at)
            .recordDesignation(newSource, by("intake-n"), "SIGNED-7", at)
        assertThatThrownBy { again.confirmRedesignation(by("intake-n"), on, at) }
            .isInstanceOf(SameMakerCheckerException::class.java)
        val done = again.confirmRedesignation(by("intake-c"), on, at)
        assertThat(done.redesignation?.completion?.designation?.by).isEqualTo("intake-n")
        assertThat(done.enforcedAccountId).isEqualTo(newSource)
    }
}
