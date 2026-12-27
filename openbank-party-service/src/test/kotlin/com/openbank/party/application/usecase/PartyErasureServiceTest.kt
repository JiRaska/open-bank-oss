// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.gdpr.ErasureAction
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.party.application.port.out.PartyAccountGuardPort
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.application.port.out.PartyLoanGuardPort
import com.openbank.party.application.port.out.PartyProtectionGuardPort
import com.openbank.party.domain.model.ErasureBlocker
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.PartyErasureBlockedException
import com.openbank.party.domain.model.PartyErasureHold
import com.openbank.party.domain.model.RejectedErasureReportException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class PartyErasureServiceTest {
    private val party = UUID.randomUUID()
    private val now = Instant.parse("2026-12-24T10:00:00Z")
    private val accounts = mockk<PartyAccountGuardPort> { coEvery { findOpenAccounts(party) } returns emptyList() }
    private val protection = mockk<PartyProtectionGuardPort> { coEvery { hasRequestInProgress(party) } returns false }
    private val loans = mockk<PartyLoanGuardPort> { coEvery { hasOpenCredit(party) } returns false }
    private val erasures = mockk<PartyErasureRepository> {
        coEvery { mergeGroup(party) } returns setOf(party)
        coEvery { holds(party) } returns emptyList()
        coEvery { erase(any(), any(), any(), any()) } returns true
    }
    private val service = PartyErasureService(
        erasures,
        accounts,
        protection,
        loans,
        mockk(relaxed = true),
        Clock.fixed(now, ZoneOffset.UTC),
        listOf(" openbank-b-service", "openbank-a-service "),
    )

    @Test
    fun `an unblocked party is erased and every expected service has to answer`(): Unit = runBlocking {
        service.erase(party)
        coVerify(exactly = 1) {
            erasures.erase(
                match { it.single().aggregateId == party && it.single().occurredAt == now },
                setOf("openbank-a-service", "openbank-b-service"),
                party,
                null,
            )
        }
    }

    @Test
    fun `every id of a merged person is asked for and erased`(): Unit = runBlocking {
        val duplicate = UUID.randomUUID()
        coEvery { erasures.mergeGroup(party) } returns setOf(party, duplicate)
        coEvery { erasures.holds(duplicate) } returns emptyList()
        coEvery { accounts.findOpenAccounts(duplicate) } returns emptyList()
        coEvery { protection.hasRequestInProgress(duplicate) } returns false
        coEvery { loans.hasOpenCredit(duplicate) } returns true

        assertThatThrownBy { runBlocking { service.erase(party) } }
            .isInstanceOf(PartyErasureBlockedException::class.java)
        coVerify(exactly = 0) { erasures.erase(any(), any(), any(), any()) }

        coEvery { loans.hasOpenCredit(duplicate) } returns false
        assertThat(service.erase(party)).containsExactly(party, duplicate)
        coVerify(exactly = 1) {
            erasures.erase(match { e -> e.map { it.aggregateId } == listOf(party, duplicate) }, any(), party, null)
        }
    }

    @Test
    fun `every blocker is named at once and nothing is erased`() {
        coEvery { accounts.findOpenAccounts(party) } returns listOf("CZ00")
        coEvery { protection.hasRequestInProgress(party) } returns true
        coEvery { loans.hasOpenCredit(party) } returns true
        coEvery { erasures.holds(party) } returns listOf(hold(released = false))

        assertThatThrownBy { runBlocking { service.erase(party) } }
            .isInstanceOfSatisfying(PartyErasureBlockedException::class.java) {
                assertThat(it.blockers).containsExactlyInAnyOrder(*ErasureBlocker.entries.toTypedArray())
                assertThat(it.message).doesNotContain("CZ00")
            }
        coVerify(exactly = 0) { erasures.erase(any(), any(), any(), any()) }
    }

    @Test
    fun `a guard that cannot answer stops the erasure`() {
        val failures = listOf<() -> Unit>(
            { coEvery { accounts.findOpenAccounts(party) } throws IllegalStateException("down") },
            { coEvery { protection.hasRequestInProgress(party) } throws IllegalStateException("down") },
            { coEvery { loans.hasOpenCredit(party) } throws IllegalStateException("down") },
        )
        failures.forEach { fail ->
            fail()
            assertThatThrownBy { runBlocking { service.erase(party) } }.hasMessage("down")
        }
        coVerify(exactly = 0) { erasures.erase(any(), any(), any(), any()) }
    }

    @Test
    fun `a released hold does not block`(): Unit = runBlocking {
        coEvery { erasures.holds(party) } returns listOf(hold(released = true))
        service.erase(party)
        coVerify(exactly = 1) { erasures.erase(any(), any(), any(), any()) }
    }

    @Test
    fun `a report is stored only for an expected service and a time that has come`(): Unit = runBlocking {
        val answer =
            ErasureReport("openbank-a-service", party, now, now, listOf(ErasureItem("x", ErasureAction.ERASED, 1)))
        listOf(
            answer.copy(service = "openbank-c-service"),
            answer.copy(erasedAt = now.plusSeconds(3600)),
            answer.copy(reportedAt = now.plusSeconds(3600)),
        ).forEach { report ->
            assertThatThrownBy { runBlocking { service.record(report) } }
                .isInstanceOf(RejectedErasureReportException::class.java)
        }
        coVerify(exactly = 0) { erasures.record(any()) }

        coEvery { erasures.record(answer) } returns Unit
        service.record(answer)
        coVerify(exactly = 1) { erasures.record(answer) }
    }

    private fun hold(released: Boolean) = PartyErasureHold(
        UUID.randomUUID(),
        party,
        ErasureHoldReason.LITIGATION,
        "C-1",
        "staff",
        now,
        releasedBy = "staff".takeIf { released },
        releasedAt = now.takeIf { released },
    )
}
