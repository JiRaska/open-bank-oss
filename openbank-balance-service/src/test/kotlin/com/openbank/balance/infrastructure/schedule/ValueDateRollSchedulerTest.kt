// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.out.AccountCurrency
import com.openbank.balance.application.port.out.BalanceEventPublisher
import com.openbank.balance.application.port.out.BalanceRepository
import com.openbank.balance.domain.model.Balance
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import com.openbank.libs.testing.lock.NoOpClusterLock
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class ValueDateRollSchedulerTest {
    private val clock = Clock.fixed(Instant.parse("2026-07-18T10:00:00Z"), ZoneOffset.UTC)
    private val accountingClock = AccountingClock(clock)
    private val balanceRepo = mockk<BalanceRepository>()
    private val publisher = mockk<BalanceEventPublisher>(relaxUnitFun = true)
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()

    private fun scheduler(lock: ClusterLock = NoOpClusterLock()) =
        ValueDateRollScheduler(balanceRepo, publisher, accountingClock, lock).apply {
            domainMetrics = metrics
            registerLiveness(StartupEvent())
        }

    @BeforeEach
    fun stubMetrics() {
        every { metrics.registerWorkflowLiveness("balance-value-date-roll", any()) } returns recorder
    }

    @Test
    fun `a day without maturities reports nothing to do`(): Unit = runBlocking {
        coEvery { balanceRepo.findCreditsMaturingOn(accountingClock.today()) } returns emptyList()

        scheduler().rollDaily()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 0, failedByReason = mapOf("missing_balance" to 0, "roll_failed" to 0))
        }
        coVerify(exactly = 0) { publisher.publish(any()) }
    }

    @Test
    fun `a missing balance degrades the roll without blocking a later announcement`(): Unit = runBlocking {
        val missing = AccountCurrency(UUID.randomUUID(), "CZK")
        val present = AccountCurrency(UUID.randomUUID(), "CZK")
        coEvery { balanceRepo.findCreditsMaturingOn(accountingClock.today()) } returns listOf(missing, present)
        coEvery { balanceRepo.findByAccountIdAndCurrency(missing.accountId, missing.currency) } returns null
        coEvery { balanceRepo.findByAccountIdAndCurrency(present.accountId, present.currency) } returns balance(present)
        coEvery { balanceRepo.sumNotYetEffectiveCredit(present.accountId, present.currency, any()) } returns
            BigDecimal.ZERO

        scheduler().rollDaily()

        coVerify(exactly = 1) { publisher.publish(match { it.accountId == present.accountId }) }
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("missing_balance" to 1, "roll_failed" to 0))
        }
    }

    @Test
    fun `failed lock commit propagates without reporting success`(): Unit = runBlocking {
        val failure = IllegalStateException("lock transaction failed")
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                block()
                verify { recorder wasNot Called }
                throw failure
            }
        }
        coEvery { balanceRepo.findCreditsMaturingOn(accountingClock.today()) } returns emptyList()

        assertThat(runCatching { scheduler(lock).rollDaily() }.exceptionOrNull()).isSameAs(failure)

        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { recorder.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { balanceRepo.findCreditsMaturingOn(any()) } throws cancelled

        assertThat(runCatching { scheduler().rollDaily() }.exceptionOrNull()).isSameAs(cancelled)

        verify { recorder wasNot Called }
    }

    private fun balance(key: AccountCurrency) = Balance(
        id = UUID.randomUUID(),
        accountId = key.accountId,
        currency = key.currency,
        bookedAmount = BigDecimal.TEN,
        availableAmount = BigDecimal.TEN,
        reservedAmount = BigDecimal.ZERO,
        pendingAmount = BigDecimal.ZERO,
        updatedAt = OffsetDateTime.now(clock),
        version = 0,
    )
}
