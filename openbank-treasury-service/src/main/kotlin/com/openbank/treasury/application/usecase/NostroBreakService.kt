// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.treasury.application.port.`in`.NostroBreakSweep
import com.openbank.treasury.application.port.`in`.NostroBreakUseCase
import com.openbank.treasury.application.port.`in`.NostroBreakView
import com.openbank.treasury.application.port.`in`.NostroReconciliationUseCase
import com.openbank.treasury.application.port.out.NostroAccountNotFoundException
import com.openbank.treasury.application.port.out.NostroBreakRepository
import com.openbank.treasury.application.port.out.NostroStatementRepository
import com.openbank.treasury.application.port.out.StatementNotFoundException
import com.openbank.treasury.domain.model.BreakAlertPolicy
import com.openbank.treasury.domain.model.BreakChanges
import com.openbank.treasury.domain.model.NostroBreak
import com.openbank.treasury.domain.model.NostroBreakAged
import com.openbank.treasury.domain.model.NostroBreakBook
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * Nostro reconciliation breaks (ADR-0315 D7): what a reconciliation leaves unmatched is recorded
 * with the day it was first seen, ages in business days, resolves when a later reconciliation
 * matches it, and alerts ONCE when it passes [policy]. Nothing here posts to the ledger — a break
 * is for a person to resolve.
 */
class NostroBreakService(
    private val statements: NostroStatementRepository,
    private val reconciliation: NostroReconciliationUseCase,
    private val breakRepo: NostroBreakRepository,
    accounts: Map<String, String>,
    override val policy: BreakAlertPolicy,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) : NostroBreakUseCase {

    /**
     * Where the previous sweep stopped in the ordered out-of-window set. The next pass starts after
     * it and wraps, so every statement with an open break is visited within ceil(n / bound) passes
     * instead of the same lowest ids every time. Per instance: a restart only restarts the rotation.
     */
    private val cursor = AtomicReference<UUID?>(null)

    private val ibans: Set<String> = accounts.keys.map { normalize(it) }.toSet()

    override suspend fun observe(statementId: UUID): BreakChanges {
        val stored = statements.findById(statementId) ?: throw StatementNotFoundException(statementId)
        val r = reconciliation.reconcile(statementId)
        val s = stored.statement
        val existing = breakRepo.inScope(stored.glCode, statementId, s.firstDate, s.lastDate)
        val changes = NostroBreakBook.observe(r, statementId, existing, bankToday(), Ids::newId)
        if (!changes.isEmpty) breakRepo.apply(changes)
        return changes
    }

    override suspend fun sweepWithProgress(today: LocalDate, onWorkCompleted: () -> Unit): NostroBreakSweep {
        val failures = mutableListOf<Throwable>()
        val recent = statements.statementIdsSince(today.minusDays(LOOKBACK_DAYS))
        // An open break whose statement has left the lookback window is still re-reconciled, or a
        // late ledger booking could never resolve it and its alert could never clear. Bounded, and
        // idempotent: observe() applies only the difference between a reconciliation and the book.
        val older = nextOutOfWindow(
            breakRepo.open().map { it.statementUuid }.distinct().sorted().filterNot { it in recent },
        )
        val ids = recent + older
        ids.forEach { id ->
            try {
                observe(id)
                onWorkCompleted()
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                // One statement the ledger cannot answer for must not stop the others being aged.
                failures += e
            }
        }
        val open = breakRepo.open()
        val aged = open.filter { policy.isAged(it, today) }
        var alerted = 0
        // No `alertedAt == null` pre-filter on purpose: the repository's conditional UPDATE is the one
        // claim, so exactly-once holds across pods and is exercised on every pass, not only in a race.
        aged.forEach { b ->
            val now = Instant.now(clock)
            val payload = NostroBreakAged(
                breakId = b.id,
                iban = b.iban,
                glCode = b.glCode,
                currency = b.currency,
                side = b.side,
                ourSide = b.ourSide,
                amount = b.amount,
                bookingDate = b.bookingDate,
                firstSeenOn = b.firstSeenOn,
                ageBusinessDays = b.ageBusinessDays(today),
                thresholdDays = policy.ageDays,
                occurredAt = now,
            )
            if (breakRepo.markAlerted(
                    b.id,
                    now,
                    NostroBreakAged.EVENT_TYPE,
                    objectMapper.writeValueAsString(payload),
                )
            ) {
                alerted++
                onWorkCompleted()
            }
        }
        return NostroBreakSweep(ids.size, failures, open.size, aged.size, alerted)
    }

    override suspend fun breaks(iban: String, includeResolved: Boolean): List<NostroBreakView> {
        val account = normalize(iban)
        if (account !in ibans) throw NostroAccountNotFoundException(account)
        val today = bankToday()
        return breakRepo.byIban(account, includeResolved)
            .sortedWith(compareBy({ it.firstSeenOn }, { it.bookingDate }, { it.breakKey }))
            .map { view(it, today) }
    }

    private fun view(b: NostroBreak, today: LocalDate) =
        NostroBreakView(b, b.ageBusinessDays(today), policy.isAged(b, today))

    private fun nextOutOfWindow(candidates: List<UUID>): List<UUID> {
        if (candidates.size <= MAX_OUT_OF_WINDOW_STATEMENTS) return candidates
        val after = cursor.get()
        val start = after?.let { c -> candidates.indexOfFirst { it > c }.takeIf { it >= 0 } } ?: 0
        val batch = (candidates.drop(start) + candidates.take(start)).take(MAX_OUT_OF_WINDOW_STATEMENTS)
        cursor.set(batch.last())
        return batch
    }

    /** The Prague bank day, never the pod's UTC default: after 22:00/23:00 UTC that is already tomorrow. */
    private fun bankToday(): LocalDate = AccountingClock.bank(clock).today()

    private fun normalize(iban: String) = iban.replace(" ", "").uppercase()

    private companion object {
        /**
         * Statements closing within this many days are re-reconciled on every sweep, so a ledger
         * line booked late resolves the break it caused. Older open breaks keep ageing untouched.
         */
        const val LOOKBACK_DAYS = 31L

        /**
         * At most this many older statements re-reconciled per sweep for their open breaks, so a
         * backlog of ancient breaks cannot turn one hourly pass into hundreds of ledger reads.
         */
        const val MAX_OUT_OF_WINDOW_STATEMENTS = 50
    }
}
