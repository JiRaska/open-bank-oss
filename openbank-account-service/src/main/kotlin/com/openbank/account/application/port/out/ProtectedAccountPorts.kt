// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.libs.domain.calendar.BusinessCalendar
import com.openbank.libs.domain.event.DomainEvent
import java.util.UUID

/** A state change and the outbox events it emits; `null` from a [ProtectedAccountTransition] means no-op. */
data class ProtectedAccountChange(val request: ProtectedAccountRequest, val events: List<DomainEvent>)

/** Minimal account facts the protected-account flow needs, read inside its transaction. */
data class AccountSnapshot(val id: UUID, val partyId: UUID, val status: AccountStatus)

/**
 * What the repository read inside the transaction, under its locks. `otherEstablishedAccountId`
 * is the account of another ESTABLISHED request of the same debtor (read under the per-debtor
 * lock, only when asked); `proposedAccount` is the proposed account re-read `FOR SHARE` (only
 * when asked; null if it no longer exists).
 */
data class TransitionContext(val otherEstablishedAccountId: UUID?, val proposedAccount: AccountSnapshot?)

/** Runs inside the repository's transaction with the request row locked. */
fun interface ProtectedAccountTransition {
    fun apply(current: ProtectedAccountRequest, context: TransitionContext): ProtectedAccountChange?
}

interface ProtectedAccountRequestRepository {
    /** Insert a new request and its [events] to the outbox in ONE transaction. */
    suspend fun create(request: ProtectedAccountRequest, events: List<DomainEvent>): ProtectedAccountRequest

    /**
     * Load [id] `FOR UPDATE`, optionally take the per-debtor advisory lock and read the debtor's
     * other established protected account, apply [transition], then write the row (versioned) and
     * its events — all in one transaction. Returns the stored state, or the unchanged one on no-op.
     */
    suspend fun transition(
        id: UUID,
        serializeDebtor: Boolean,
        loadProposedAccount: Boolean,
        transition: ProtectedAccountTransition,
    ): ProtectedAccountRequest

    suspend fun findById(id: UUID): ProtectedAccountRequest?

    suspend fun findByAccountId(accountId: UUID): ProtectedAccountRequest?

    /** Ids of not-yet-established, not-yet-escalated requests, oldest due date first. */
    suspend fun findOpenUnescalatedIds(limit: Int): List<UUID>
}

/**
 * The working-day calendar for statutory (o.s.ř.) deadlines. A port, not a direct
 * `BusinessCalendar.certis()` call, because a clearing calendar and the statutory calendar are
 * different concepts that happen to share a holiday set today.
 */
fun interface StatutoryCalendarPort {
    fun czStatutory(): BusinessCalendar
}

/**
 * Is [account] currently under an enforcement restriction (exekuční blokace)? Establishing a
 * protected account on such an account would release seized funds, so it is allowed only when the
 * court notice designates that very account.
 */
fun interface EnforcementRestrictionPort {
    fun isUnderEnforcement(account: AccountSnapshot): Boolean
}
