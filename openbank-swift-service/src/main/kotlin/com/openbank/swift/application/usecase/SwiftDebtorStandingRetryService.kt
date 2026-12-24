// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.openbank.swift.application.port.out.SwiftDebtorStandingRetryPort
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.SwiftMessage
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Checks again the MT103s that got no debtor standing answer or whose release did not finish (#15724). A due message goes through
 * the whole release path once more, sanctions screening included. The scheme claim still decides
 * who submits, so two sweeps cannot send one message twice.
 */
@ApplicationScoped
class SwiftDebtorStandingRetryService(
    private val retry: SwiftDebtorStandingRetryPort,
    private val repo: SwiftRepository,
    private val swift: SwiftService,
    private val standing: SwiftDebtorStanding,
    private val policy: DebtorStandingRetryPolicy,
    private val clock: Clock,
) {
    suspend fun due(limit: Int): List<UUID> = retry.dueIds(Instant.now(clock), limit)

    /** The message after one more check, or null when another sweep or an operator got there first. */
    suspend fun retry(id: UUID): SwiftMessage? {
        val now = Instant.now(clock)
        val attempt = retry.claim(id, now, policy.leaseUntil(now)) ?: return null
        val message = repo.findById(id) ?: return null
        // Reached when an earlier sweep died during the last allowed check, or none ran for too long.
        if (policy.isOver(attempt, message.createdAt, now)) return standing.exhaust(message)
        return swift.release(message)
    }
}
