// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.openbank.swift.domain.model.SwiftMessage
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class DebtorStandingRetryPolicyTest {
    private val now = Instant.parse("2026-05-27T10:00:00Z")
    private val policy = DebtorStandingRetryPolicy(
        base = Duration.ofMinutes(1),
        max = Duration.ofMinutes(4),
        maxRetries = 3,
        deadline = Duration.ofMinutes(15),
        lease = Duration.ofMinutes(5),
        valueDateTolerance = 1,
    )

    private var at = now

    private fun isOver(
        created: Instant,
        resumed: Instant?,
        valueDate: String,
        attempt: Int = 1,
        currency: String = "EUR",
    ): Boolean {
        val message = mockk<SwiftMessage>()
        every { message.createdAt } returns created
        every { message.releaseWindowStartedAt } returns resumed
        every { message.valueDate } returns valueDate
        every { message.currency } returns currency
        return policy.isOver(attempt, message, at)
    }

    @Test
    fun `the deadline runs from creation, and from the resumption once a person let the message go on`() {
        val old = now.minus(Duration.ofHours(3))
        assertThat(isOver(old, null, "20260527")).isTrue()
        assertThat(isOver(old, now.minusSeconds(60), "20260527")).isFalse()
        assertThat(isOver(old, now.minus(Duration.ofMinutes(16)), "20260527")).isTrue()
        assertThat(isOver(old, now, "20260527", attempt = 4)).isTrue()
    }

    @Test
    fun `a resumed message whose value date is too old is over, a message never held is not judged by it`() {
        assertThat(isOver(now, now, "20260526")).isFalse()
        assertThat(isOver(now, now, "20260525")).isTrue()
        assertThat(isOver(now, now, "20261399")).isTrue()
        assertThat(isOver(now, null, "20200101")).isFalse()
    }

    @Test
    fun `the tolerance counts business days of the currency, not calendar days`() {
        // Monday: the business day before is Friday.
        at = Instant.parse("2026-06-01T10:00:00Z")
        assertThat(isOver(at, at, "20260529")).isFalse()
        assertThat(isOver(at, at, "20260528")).isTrue()
        // Tuesday after Easter: TARGET is closed on Good Friday and Easter Monday, a currency without a
        // calendar of its own only at the weekend.
        at = Instant.parse("2026-04-07T10:00:00Z")
        assertThat(isOver(at, at, "20260402")).isFalse()
        assertThat(isOver(at, at, "20260401")).isTrue()
        assertThat(isOver(at, at, "20260402", currency = "USD")).isTrue()
        assertThat(isOver(at, at, "20260406", currency = "USD")).isFalse()
    }
}
