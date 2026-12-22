// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Money
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class SignalBackoffTest {
    private var now = Instant.parse("2026-12-18T08:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }
    private val backoff = SignalBackoff(clock)
    private val first = operation("first")

    @Test
    fun `a day long outage sends far fewer signals than a workflow accepts`() {
        var signals = 0
        repeat((Duration.ofDays(1).toSeconds() / 2).toInt()) {
            backoff.due(listOf(first)).forEach {
                signals++
                backoff.attempted(it.id)
            }
            now = now.plusSeconds(2)
        }

        assertTrue(signals in 100..200, "signals in a day: $signals")
    }

    @Test
    fun `a failed signal remains retryable after its delay`() {
        assertEquals(listOf(first), backoff.due(listOf(first)))
        backoff.attempted(first.id)
        assertTrue(backoff.due(listOf(first)).isEmpty())
        now = now.plusSeconds(2)
        assertEquals(listOf(first), backoff.due(listOf(first)))
    }

    @Test
    fun `waiting for one operation does not delay another, and a finished one starts afresh`() {
        backoff.attempted(first.id)
        val second = operation("second")
        assertEquals(listOf(second), backoff.due(listOf(first, second)))

        backoff.due(listOf(second))
        assertEquals(listOf(first), backoff.due(listOf(first)))
    }

    private fun operation(id: String) = AccountingOperation(
        id,
        AccountingKind.FUNDING,
        id,
        id,
        Money.czk("100"),
        "alice",
        LocalDate.parse("2026-12-18"),
        id,
        id,
    )
}
