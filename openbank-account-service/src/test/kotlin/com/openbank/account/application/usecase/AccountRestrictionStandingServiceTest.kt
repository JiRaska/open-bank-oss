// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.libs.restriction.RevisionOutcome
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class AccountRestrictionStandingServiceTest {
    private val now = Instant.parse("2026-12-10T00:00:00Z")
    private val coverage = object : AccountRestrictionCoverage {
        override suspend fun verifiedAt(): Instant = now
    }

    @Test
    fun `projection database read failure returns unknown standing`(): Unit = runBlocking {
        val service = AccountRestrictionStandingService(
            FailingProjection,
            coverage,
            Clock.fixed(now, ZoneOffset.UTC),
        )

        val result = service.standing(UUID.randomUUID(), UUID.randomUUID(), Duration.ofMinutes(5))

        assertThat(result.standing).isNull()
        assertThat(result.activeRestrictionIds).isEmpty()
        assertThat(result.fresh).isFalse()
    }

    @Test
    fun `page standing reads coverage once and projects every account`(): Unit = runBlocking {
        var coverageReads = 0
        val projectedAccounts = mutableListOf<Pair<UUID, UUID>>()
        val pageCoverage = object : AccountRestrictionCoverage {
            override suspend fun verifiedAt(): Instant {
                coverageReads += 1
                return now
            }
        }
        val pageProjection = object : AccountRestrictionProjection {
            override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
            override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
            override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> {
                projectedAccounts += accountId to partyId
                return emptyList()
            }

            override suspend fun watermark(): AccountRestrictionWatermark? = null
        }
        val service = AccountRestrictionStandingService(
            pageProjection,
            pageCoverage,
            Clock.fixed(now, ZoneOffset.UTC),
        )
        val accounts = listOf(UUID.randomUUID() to UUID.randomUUID(), UUID.randomUUID() to UUID.randomUUID())

        val result = service.standings(accounts, Duration.ofMinutes(5))

        assertThat(coverageReads).isEqualTo(1)
        assertThat(projectedAccounts).containsExactlyElementsOf(accounts)
        assertThat(result.keys).containsExactlyInAnyOrderElementsOf(accounts.map { it.first })
        assertThat(result.values).allMatch { it.standing?.mayDebit == true && it.fresh }
    }

    @Test
    fun `invalid freshness remains a programming error during projection outage`(): Unit = runBlocking {
        val service = AccountRestrictionStandingService(
            FailingProjection,
            coverage,
            Clock.fixed(now, ZoneOffset.UTC),
        )

        assertThatThrownBy {
            runBlocking { service.standing(UUID.randomUUID(), UUID.randomUUID(), Duration.ZERO) }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("freshness must be positive")
    }

    private object FailingProjection : AccountRestrictionProjection {
        override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
        override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
        override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> =
            throw ProjectionUnavailable("projection database unavailable")

        override suspend fun watermark(): AccountRestrictionWatermark? = null
    }

    private class ProjectionUnavailable(message: String) : RuntimeException(message)
}
