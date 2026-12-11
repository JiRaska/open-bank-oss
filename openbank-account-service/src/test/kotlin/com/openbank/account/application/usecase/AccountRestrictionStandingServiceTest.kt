// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.libs.restriction.RevisionOutcome
import kotlinx.coroutines.CancellationException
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
    fun `page standing reads coverage once and projects one batch`(): Unit = runBlocking {
        var coverageReads = 0
        val projectedBatches = mutableListOf<List<Pair<UUID, UUID>>>()
        val pageCoverage = object : AccountRestrictionCoverage {
            override suspend fun verifiedAt(): Instant {
                coverageReads += 1
                return now
            }
        }
        val pageProjection = object : AccountRestrictionProjection {
            override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
            override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
            override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> =
                error("page must use the batch projection read")

            override suspend fun findForAccounts(
                accounts: List<Pair<UUID, UUID>>,
            ): Map<UUID, List<AccountRestriction>> {
                projectedBatches += accounts
                return accounts.associate { it.first to emptyList() }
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
        assertThat(projectedBatches).containsExactly(accounts)
        assertThat(result.keys).containsExactlyInAnyOrderElementsOf(accounts.map { it.first })
        assertThat(result.values).allMatch { it.standing?.mayDebit == true && it.fresh }
    }

    @Test
    fun `empty page performs no coverage or projection reads`(): Unit = runBlocking {
        var coverageReads = 0
        var projectionReads = 0
        val noReadCoverage = object : AccountRestrictionCoverage {
            override suspend fun verifiedAt(): Instant {
                coverageReads += 1
                return now
            }
        }
        val noReadProjection = object : AccountRestrictionProjection {
            override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
            override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
            override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> = emptyList()
            override suspend fun findForAccounts(
                accounts: List<Pair<UUID, UUID>>,
            ): Map<UUID, List<AccountRestriction>> {
                projectionReads += 1
                return emptyMap()
            }

            override suspend fun watermark(): AccountRestrictionWatermark? = null
        }
        val service = AccountRestrictionStandingService(
            noReadProjection,
            noReadCoverage,
            Clock.fixed(now, ZoneOffset.UTC),
        )

        assertThat(service.standings(emptyList(), Duration.ofMinutes(5))).isEmpty()
        assertThat(coverageReads).isZero()
        assertThat(projectionReads).isZero()
    }

    @Test
    fun `a missing batch entry fails closed only for that account`(): Unit = runBlocking {
        val present = UUID.randomUUID() to UUID.randomUUID()
        val missing = UUID.randomUUID() to UUID.randomUUID()
        val batchProjection = object : AccountRestrictionProjection {
            override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
            override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
            override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> = emptyList()
            override suspend fun findForAccounts(
                accounts: List<Pair<UUID, UUID>>,
            ): Map<UUID, List<AccountRestriction>> = mapOf(present.first to emptyList())
            override suspend fun watermark(): AccountRestrictionWatermark? = null
        }
        val service = AccountRestrictionStandingService(
            batchProjection,
            coverage,
            Clock.fixed(now, ZoneOffset.UTC),
        )

        val result = service.standings(listOf(present, missing), Duration.ofMinutes(5))

        assertThat(result.getValue(present.first).standing?.mayDebit).isTrue()
        assertThat(result.getValue(missing.first).standing).isNull()
        assertThat(result.getValue(missing.first).fresh).isFalse()
    }

    @Test
    fun `batch projection cancellation is not converted to unknown standing`() {
        val cancellingProjection = object : AccountRestrictionProjection by FailingProjection {
            override suspend fun findForAccounts(
                accounts: List<Pair<UUID, UUID>>,
            ): Map<UUID, List<AccountRestriction>> = throw CancellationException("cancelled")
        }
        val service = AccountRestrictionStandingService(
            cancellingProjection,
            coverage,
            Clock.fixed(now, ZoneOffset.UTC),
        )

        assertThatThrownBy {
            runBlocking { service.standings(listOf(UUID.randomUUID() to UUID.randomUUID()), Duration.ofMinutes(5)) }
        }.isInstanceOf(CancellationException::class.java)
            .hasMessage("cancelled")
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

        override suspend fun findForAccounts(
            accounts: List<Pair<UUID, UUID>>,
        ): Map<UUID, List<AccountRestriction>> = throw ProjectionUnavailable("projection database unavailable")

        override suspend fun watermark(): AccountRestrictionWatermark? = null
    }

    private class ProjectionUnavailable(message: String) : RuntimeException(message)
}
