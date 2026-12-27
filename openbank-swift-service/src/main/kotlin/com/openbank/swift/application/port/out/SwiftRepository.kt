// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.port.out

import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import java.time.Instant
import java.util.UUID

/** Outbound persistence port for the SWIFT message aggregate. */
interface SwiftRepository : SwiftBookingWrites {

    /**
     * Persists [msg]. A non-null [standingCheckAt] puts it on the debtor standing retry schedule in the
     * same transaction, so a message whose release never finished is picked up again (#15724).
     */
    suspend fun save(msg: SwiftMessage, standingCheckAt: Instant? = null): SwiftMessage

    /** Atomically persist [msg] and write [outbox] and [notice] in the same transaction (transactional-outbox pattern). */
    suspend fun saveWithOutbox(
        msg: SwiftMessage,
        outbox: SwiftOutboxMessage,
        notice: SwiftOutboxMessage? = null,
    ): SwiftMessage

    /**
     * Stores an operator's decision [msg], [outbox] and [notice] in one transaction, only while the stored message
     * still has the status [from] the operator saw. A VALIDATED message claimed for the scheme may
     * already have been sent, so it is refused too.
     *
     * @throws com.openbank.libs.domain.error.ResourceConflictException when nothing was written
     */
    suspend fun decideByOperator(
        msg: SwiftMessage,
        from: SwiftStatus,
        outbox: SwiftOutboxMessage,
        notice: SwiftOutboxMessage? = null,
    ): SwiftMessage

    suspend fun findById(id: UUID): SwiftMessage?

    suspend fun findByIdempotencyKey(key: String): SwiftMessage?

    suspend fun listAllMessages(): List<SwiftMessage>

    suspend fun findByStatus(status: SwiftStatus): List<SwiftMessage>

    /**
     * Commits the dispatch claim before the scheme call. True only for the winner, and only while
     * the message is still VALIDATED and unclaimed.
     */
    suspend fun claimSchemeDispatch(id: UUID, dispatchedAt: Instant): Boolean

    /**
     * Stores the REJECTED [msg], [outbox] and [notice] in one transaction, only while the stored message is
     * VALIDATED and unclaimed. Otherwise nothing is written. Returns the message as stored.
     */
    suspend fun rejectUndispatched(
        msg: SwiftMessage,
        outbox: SwiftOutboxMessage,
        notice: SwiftOutboxMessage? = null,
    ): SwiftMessage
}
