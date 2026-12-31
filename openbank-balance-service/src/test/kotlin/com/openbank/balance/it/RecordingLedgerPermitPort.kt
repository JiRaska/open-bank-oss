// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.it

import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LedgerPermitRevocation
import com.openbank.balance.application.port.out.PermitRequest
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stands in for the ledger in Balance ITs (no ITs may reach a downstream service). Every account
 * is enrolled at revision 7; [refuse] makes the ledger answer 409. The ledger half of the contract
 * is LedgerProtectedAmountPermitIT, which drives the real endpoint with the same request shape.
 */
@Alternative
@Priority(1)
@ApplicationScoped
class RecordingLedgerPermitPort : LedgerPermitPort {
    val issued = CopyOnWriteArrayList<PermitRequest>()

    @Volatile
    var refuse = false

    /** What the ledger answers to a revocation; OPEN (fail closed) unless a test says otherwise. */
    val revocations = java.util.concurrent.ConcurrentHashMap<UUID, LedgerPermitRevocation>()

    /** Every transaction whose permit the service asked to revoke. */
    val revokeRequests = CopyOnWriteArrayList<UUID>()

    override suspend fun accountRevision(accountId: UUID): Long = REVISION

    override suspend fun revoke(accountId: UUID, currency: String, transactionId: UUID): LedgerPermitRevocation {
        revokeRequests += transactionId
        return revocations[transactionId] ?: LedgerPermitRevocation.OPEN
    }

    override suspend fun issue(request: PermitRequest): Boolean {
        if (refuse) return false
        issued += request
        return true
    }

    companion object {
        const val REVISION = 7L
    }
}
