// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.application.port.out.SwiftScreeningCasePort
import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningCaseVerdict
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The port's contract without a database; `SwiftScreeningHoldIT` covers the SQL. */
class InMemoryScreeningCases : SwiftScreeningCasePort {
    val stored = linkedMapOf<UUID, ScreeningCase>()
    val opened = mutableSetOf<UUID>()
    val nextAt = mutableMapOf<UUID, Instant>()

    val heldEvents = mutableListOf<SwiftOutboxMessage>()

    /** Holds whose event cannot be written again. */
    val failing = mutableSetOf<UUID>()

    override suspend fun record(case: ScreeningCase, heldEvent: (ScreeningCase) -> SwiftOutboxMessage): ScreeningCase {
        val same = stored.values.firstOrNull {
            it.messageId == case.messageId &&
                it.alertCode == case.alertCode &&
                it.verdict == case.verdict &&
                it.findings == case.findings &&
                it.decision == null
        }
        if (same != null) return same
        if (case.verdict == ScreeningCaseVerdict.REJECT) return case.also { stored[it.id] = it }
        val earlier = stored.values.count { it.messageId == case.messageId && it.review != null }
        val numbered = case.copy(review = earlier + 1)
        val event = heldEvent(numbered)
        val hold = numbered.copy(heldEvent = event.payload)
        stored[hold.id] = hold
        nextAt[hold.id] = hold.createdAt.plus(FIRST_ASK_AGAIN)
        heldEvents += event
        return hold
    }

    override suspend fun findHold(messageId: UUID, review: Int) =
        stored.values.singleOrNull { it.messageId == messageId && it.review == review }

    override suspend fun clearedFindings(messageId: UUID, alertCode: String) = stored.values
        .lastOrNull {
            it.messageId == messageId && it.alertCode == alertCode && it.verdict == ScreeningCaseVerdict.HOLD
        }
        ?.takeIf { it.decision == ScreeningDecisionOutcome.CLEARED }?.findings.orEmpty()

    override suspend fun dueUnopened(now: Instant, limit: Int) =
        stored.values.filter { it.decision == null && it.id !in opened && nextAt[it.id]?.isAfter(now) != true }.take(
            limit,
        )

    override suspend fun markOpened(caseId: UUID, at: Instant) {
        if (opened.add(caseId)) stored.computeIfPresent(caseId) { _, case -> case.copy(heldEvent = null) }
    }

    override suspend fun postpone(caseId: UUID, nextAt: Instant, again: SwiftOutboxMessage?) {
        if (caseId in opened) return
        check(again == null || caseId !in failing) { "cannot be written" }
        again?.let { heldEvents += it }
        this.nextAt[caseId] = nextAt
        stored.computeIfPresent(caseId) { _, case -> case.copy(caseAttempts = case.caseAttempts + 1) }
    }

    override suspend fun decide(caseId: UUID, decision: ScreeningDecisionOutcome, at: Instant): Boolean {
        val case = stored[caseId]?.takeIf { it.decision == null } ?: return false
        stored[caseId] = case.copy(decision = decision)
        return true
    }

    private companion object {
        val FIRST_ASK_AGAIN: Duration = Duration.ofMinutes(5)
    }
}
