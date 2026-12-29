// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.port.out

import com.openbank.swift.domain.model.DispatchResolution
import com.openbank.swift.domain.model.DispatchResolutionStatus
import com.openbank.swift.domain.model.UnrelatedDebit
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** A person's decision on a proposed resolution. */
data class DispatchDecision(
    val status: DispatchResolutionStatus,
    val by: String,
    val byPerson: String,
    val at: Instant,
    val note: String,
    val unrelatedDebits: List<UnrelatedDebit> = emptyList(),
)

/** Every write locks the message row first, so it cannot race the scheme claim, a sweep or an operator. */
interface DispatchResolutionPort {
    /**
     * Stores [resolution] while the message still carries the same open claim. The same [key] with the
     * same content returns the stored one.
     *
     * @throws com.openbank.libs.domain.error.ResourceConflictException when nothing was written
     */
    suspend fun propose(resolution: DispatchResolution, key: String): DispatchResolution

    suspend fun find(id: UUID): DispatchResolution?

    suspend fun listFor(messageId: UUID): List<DispatchResolution>

    /**
     * Stores [decision] on a PROPOSED resolution. An approval also applies the answer to the message, with
     * [outbox] for a status change and [notice] for the customer, in the same transaction.
     *
     * @throws com.openbank.libs.domain.error.ResourceConflictException when nothing was written
     */
    suspend fun decide(
        id: UUID,
        decision: DispatchDecision,
        outbox: SwiftOutboxMessage?,
        notice: SwiftOutboxMessage? = null,
    ): DispatchResolution
}

/** A debit of a customer account as transaction-service reports it. */
data class AccountDebit(val transactionId: UUID?, val amount: BigDecimal?, val texts: List<String>)

/** The debits could not be read completely, so nothing can be said about them. */
class AccountDebitsUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

interface AccountDebitPort {
    /**
     * Every debit of [accountId] initiated at or after [since], failed ones excluded.
     *
     * @throws AccountDebitsUnavailableException when the list is not known to be complete
     */
    suspend fun debitsSince(accountId: UUID, since: Instant): List<AccountDebit>
}
