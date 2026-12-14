// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.port.out.PassportCommitment
import com.openbank.account.application.port.out.PassportOpeningJob
import com.openbank.account.application.usecase.AccountService
import com.openbank.account.application.usecase.PassportOpeningRecoveryResult
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Duration

class PassportOpeningRecoveryTest {
    private val passport = mockk<PassportCommitment>()
    private val accounts = mockk<AccountService>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns recorder }
    private val scheduler = PassportOpeningRecovery(passport, accounts, metrics, Duration.ofSeconds(10))

    @Test
    fun `records held and failed openings while continuing to the next claimed job`(): Unit = runBlocking {
        val held = mockk<PassportOpeningJob>()
        val failed = mockk<PassportOpeningJob>()
        val committed = mockk<PassportOpeningJob>()
        coEvery { passport.claimOpenings(any()) } returns listOf(held, failed, committed)
        coEvery { accounts.recoverPassportOpening(held) } returns PassportOpeningRecoveryResult.HELD
        coEvery { accounts.recoverPassportOpening(failed) } throws IllegalStateException("opening failed")
        coEvery { accounts.recoverPassportOpening(committed) } returns PassportOpeningRecoveryResult.COMMITTED

        scheduler.recoverDueOpenings()

        coVerifyOrder {
            accounts.recoverPassportOpening(held)
            accounts.recoverPassportOpening(failed)
            accounts.recoverPassportOpening(committed)
        }
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("recovery_held" to 1, "recovery" to 1))
        }
    }

    @Test
    fun `a concurrent winner is no new opening`(): Unit = runBlocking {
        val replay = mockk<PassportOpeningJob>()
        coEvery { passport.claimOpenings(any()) } returns listOf(replay)
        coEvery { accounts.recoverPassportOpening(replay) } returns PassportOpeningRecoveryResult.ALREADY_COMMITTED

        scheduler.recoverDueOpenings()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 0, failedByReason = mapOf("recovery_held" to 0, "recovery" to 0))
        }
    }
}
