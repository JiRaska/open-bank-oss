// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.persistence.repository

import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.infrastructure.persistence.entity.SwiftMessageEntity
import com.openbank.swift.infrastructure.persistence.mapper.applyUpdate
import com.openbank.swift.infrastructure.persistence.mapper.toDomain
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.persistence.LockModeType

/**
 * The operator's side of the race with the scheme claim (#15724). The claim updates the same row, so
 * under this lock either the claim is visible here or it will find a message that is no longer VALIDATED.
 */
internal suspend fun PanacheRepository<SwiftMessageEntity>.writeOperatorDecision(
    message: SwiftMessage,
    from: SwiftStatus,
    outbox: SwiftOutboxMessage,
    outboxRepository: SwiftOutboxRepositoryImpl,
): SwiftMessage = Panache.withTransaction {
    find("id", message.id).withLock(LockModeType.PESSIMISTIC_WRITE).firstResult().flatMap { entity ->
        if (entity == null) throw ResourceConflictException("SWIFT message is missing")
        if (entity.status != from) {
            throw ResourceConflictException("SWIFT message ${message.id} is now ${entity.status}; read it again")
        }
        if (entity.status == SwiftStatus.VALIDATED && entity.schemeDispatchedAt != null) {
            throw ResourceConflictException("SWIFT message ${message.id} may already have been sent to the scheme")
        }
        if (isUntrackedBookingWrite(entity, message)) entity.bookingClockCovered = false
        entity.applyUpdate(message)
        outboxRepository.persistWithinCurrentTransaction(outbox).replaceWith(entity)
    }
}.awaitSuspending().toDomain()
