// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.libs.domain.calendar.BusinessCalendar
import com.openbank.libs.domain.event.DomainEvent
import java.util.UUID

interface ProtectedAccountRequestRepository {
    /** Persist [request] and its [events] to the outbox in ONE transaction. */
    suspend fun save(request: ProtectedAccountRequest, events: List<DomainEvent>): ProtectedAccountRequest

    suspend fun findById(id: UUID): ProtectedAccountRequest?

    suspend fun findByAccountId(accountId: UUID): ProtectedAccountRequest?

    suspend fun findEstablishedByParty(partyId: UUID): List<ProtectedAccountRequest>

    /** Not-yet-established, not-yet-escalated requests, oldest due date first. */
    suspend fun findOpenUnescalated(limit: Int): List<ProtectedAccountRequest>
}

/**
 * The working-day calendar for statutory (o.s.ř.) deadlines. A port, not a direct
 * `BusinessCalendar.certis()` call, because a clearing calendar and the statutory calendar are
 * different concepts that happen to share a holiday set today.
 */
fun interface StatutoryCalendarPort {
    fun czStatutory(): BusinessCalendar
}
