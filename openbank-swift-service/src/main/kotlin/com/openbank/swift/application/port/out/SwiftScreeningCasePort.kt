// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.port.out

import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import java.time.Instant
import java.util.UUID

/** Durable record of the MT103s stopped by sanctions screening and of their compliance cases (#15724). */
interface SwiftScreeningCasePort {
    /**
     * Stores [case]. For a hold it also gives it the next hold number, takes the message off the retry
     * schedule, writes [heldEvent] to the outbox and keeps a copy of it, all in one transaction, so no hold exists without the
     * request for its case. Returns the stored undecided case instead when the same stop was already
     * recorded, and then writes nothing.
     */
    suspend fun record(case: ScreeningCase, heldEvent: (ScreeningCase) -> SwiftOutboxMessage): ScreeningCase

    suspend fun findHold(messageId: UUID, review: Int): ScreeningCase?

    /** The findings of the latest hold of this message for [alertCode] if a person cleared it, else nothing. */
    suspend fun clearedFindings(messageId: UUID, alertCode: String): Set<String>

    /** Undecided stops whose compliance case is not known to be open and is due for another attempt. */
    suspend fun dueUnopened(now: Instant, limit: Int): List<ScreeningCase>

    /** The case exists now; its free text is no longer needed here and is erased. */
    suspend fun markOpened(caseId: UUID, at: Instant)

    /** Schedules the next attempt. While the case is not open, [again] goes to the outbox in the same transaction. */
    suspend fun postpone(caseId: UUID, nextAt: Instant, again: SwiftOutboxMessage? = null)

    /**
     * Stores the first decision on a case; a later one changes nothing. CLEARED also schedules the held
     * message for a new check and restarts its retry window, while it is VALIDATED and unsent.
     * False when nothing was written.
     */
    suspend fun decide(caseId: UUID, decision: ScreeningDecisionOutcome, at: Instant): Boolean
}

interface SwiftScreeningHoldQuery {
    /** When the oldest message now held by screening was stopped, or null. */
    suspend fun oldestHeldSince(): Instant?

    /** When the oldest message was stopped whose latest hold no decision can clear, or null. */
    suspend fun oldestNotClearableSince(): Instant?

    /**
     * When the oldest undecided stop was recorded whose compliance case is not known to be open, or null. A hold
     * counts only while its message is VALIDATED.
     */
    suspend fun oldestUnopenedSince(): Instant?
}
