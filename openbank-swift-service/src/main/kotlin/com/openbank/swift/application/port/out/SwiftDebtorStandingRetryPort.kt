// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.port.out

import java.time.Instant
import java.util.UUID

/**
 * Durable retry of the debtor standing check (#15724). A message is put on the schedule when it
 * is stored for release ([SwiftRepository.save]) and again by [defer] and [reopen], only while it is
 * VALIDATED and not handed to the scheme. A VALIDATED message without a scheduled time is invisible here.
 */
interface SwiftDebtorStandingRetryPort {

    /** Scheduled messages whose next check is due, oldest first. */
    suspend fun dueIds(now: Instant, limit: Int): List<UUID>

    /**
     * Counts one retry and hides the message until [leaseUntil]. Null when another sweep won or the
     * message is no longer due.
     */
    suspend fun claim(id: UUID, now: Instant, leaseUntil: Instant): Int?

    /**
     * Schedules the next check. `exhausted` when the retries are used up, in which case nothing is
     * written. Null when the message is no longer VALIDATED and unsent.
     */
    suspend fun defer(id: UUID, now: Instant, backoff: RedriveBackoff): RescheduleOutcome?

    /**
     * Clears the scheme claim and schedules the next check in one write. Only for a submission that provably
     * never left. When the retries are used up the message is due at once, and the sweep then rejects it.
     */
    suspend fun reopen(id: UUID, now: Instant, backoff: RedriveBackoff)

    /**
     * Clears the scheme claim and gives the message all its retries and a new window from [now], with the
     * next check at [nextAt]. Only for a submission that provably never left.
     */
    suspend fun restart(id: UUID, now: Instant, nextAt: Instant)
}
