// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.persistence.repository

import com.openbank.libs.persistence.outbox.AbstractPanacheOutboxRepository
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.libs.persistence.outbox.OutboxTableShape
import com.openbank.statement.application.port.out.StatementOutboxRepository
import com.openbank.statement.infrastructure.persistence.entity.StatementOutboxEntity
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock

@ApplicationScoped
class StatementOutboxRepositoryImpl(clock: Clock) :
    AbstractPanacheOutboxRepository<StatementOutboxEntity>(
        OutboxTableShape("statement_outbox"),
        StatementOutboxEntity::class.java,
        clock,
    ),
    StatementOutboxRepository,
    PanacheRepository<StatementOutboxEntity> {

    override fun persistInTransaction(message: OutboxMessage): Uni<Void> =
        persist(message.toOutboxEntity()).replaceWithVoid()
}

/** The one mapping for every statement write path: claim order and oldest age read the message's own time. */
internal fun OutboxMessage.toOutboxEntity() = StatementOutboxEntity().also {
    it.eventId = eventId
    it.synthetic = synthetic
    it.aggregateId = aggregateId
    it.eventType = eventType
    it.payload = payload
    it.status = OutboxStatus.PENDING.name
    it.attemptCount = 0
    it.createdAt = createdAt
    it.updatedAt = createdAt
}
