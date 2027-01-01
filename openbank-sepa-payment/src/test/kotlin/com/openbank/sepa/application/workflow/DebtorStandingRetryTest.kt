// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class DebtorStandingRetryTest {
    private val limit = Duration.ofMinutes(10)

    private fun delay(attempt: Int, elapsed: Duration) =
        DebtorStandingRetry.delayAfter(ActivityProgress(attempt, elapsed, limit))

    @Test
    fun `the attempts spread over about seven minutes and then end`() {
        assertThat(delay(1, Duration.ofSeconds(1))).isEqualTo(Duration.ofMinutes(1))
        assertThat(delay(2, Duration.ofSeconds(70))).isEqualTo(Duration.ofMinutes(6))
        assertThat(delay(3, Duration.ofSeconds(440))).isNull()
    }

    @Test
    fun `an attempt that started late waits only as long as the deadline allows`() {
        assertThat(delay(2, Duration.ofMinutes(4))).isEqualTo(Duration.ofMinutes(4))
    }

    @Test
    fun `an attempt after which no other fits before the deadline is the last one`() {
        assertThat(delay(1, Duration.ofMinutes(8))).isNull()
        assertThat(delay(2, Duration.ofMinutes(9))).isNull()
        assertThat(delay(2, Duration.ofMinutes(11))).isNull()
    }

    @Test
    fun `the failure carries the delay and may be retried`() {
        val failure = DebtorStandingRetry.failure(UUID.randomUUID(), Duration.ofMinutes(1))

        assertThat(failure.nextRetryDelay).isEqualTo(Duration.ofMinutes(1))
        assertThat(failure.isNonRetryable).isFalse()
    }

    @Test
    fun `a direct call outside Temporal is a first attempt`() {
        assertThat(ActivityProgress.current()).isEqualTo(ActivityProgress(1, Duration.ZERO, null))
    }
}
