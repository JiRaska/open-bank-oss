// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.party.application.port.out.PartyAccountGuardPort
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.application.port.out.PartyLoanGuardPort
import com.openbank.party.application.port.out.PartyProtectionGuardPort
import com.openbank.party.domain.model.ErasureBlocker
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.PartyErasureBlockedException
import com.openbank.party.domain.model.PartyErasureHold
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
        coEvery { withPredecessors(party) } returns setOf(party)
        coEvery { holds(party) } returns emptyList()
        coEvery { erase(party, any(), any()) } returns true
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
                party,
                match { it.eventType == "PARTY_ERASED" && it.occurredAt == now },
                setOf("openbank-a-service", "openbank-b-service"),
            )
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
        coVerify(exactly = 0) { erasures.erase(any(), any(), any()) }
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
        coVerify(exactly = 0) { erasures.erase(any(), any(), any()) }
    }

    @Test
    fun `a released hold does not block`(): Unit = runBlocking {
        coEvery { erasures.holds(party) } returns listOf(hold(released = true))
        service.erase(party)
        coVerify(exactly = 1) { erasures.erase(party, any(), any()) }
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
