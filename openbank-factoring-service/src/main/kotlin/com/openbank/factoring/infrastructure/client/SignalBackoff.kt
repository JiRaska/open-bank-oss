// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.domain.model.AccountingOperation
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Spaces out recovery signals of one operation, from two seconds up to ten minutes. A workflow accepts a
 * limited number of signals, so repeating them every two seconds through a long outage would use them up
 * and block the receivable. The memory is per pod: a restart only signals once more.
 */
class SignalBackoff(private val clock: Clock = Clock.systemUTC()) {
    private data class Attempt(val next: Instant, val delay: Duration)

    private val attempts = ConcurrentHashMap<String, Attempt>()

    /** The operations to signal now. Operations that are no longer pending are forgotten. */
    fun due(pending: List<AccountingOperation>): List<AccountingOperation> {
        attempts.keys.retainAll(pending.map { it.id }.toSet())
        val now = clock.instant()
        return pending.filter { operation -> attempts[operation.id]?.let { !it.next.isAfter(now) } ?: true }
    }

    /** Called after any completed signal attempt, including a failed one, to leave room for other work. */
    fun attempted(operationId: String) {
        attempts.compute(operationId) { _, previous ->
            val delay = previous?.delay?.multipliedBy(2)?.coerceAtMost(LONGEST) ?: FIRST
            Attempt(clock.instant() + delay, delay)
        }
    }

    private companion object {
        val FIRST: Duration = Duration.ofSeconds(2)
        val LONGEST: Duration = Duration.ofMinutes(10)
    }
}
