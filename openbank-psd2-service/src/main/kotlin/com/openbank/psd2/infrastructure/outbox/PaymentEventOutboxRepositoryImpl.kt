// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.outbox

import com.openbank.libs.persistence.outbox.AbstractPanacheOutboxRepository
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.libs.persistence.outbox.OutboxTableShape
import com.openbank.libs.persistence.outbox.PanacheOutboxEntityV2
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.Entity
import jakarta.persistence.Table
import java.time.Clock

/** Payment steps on their way to audit-service. `PgPaymentInitiationStore` writes the rows (#15016). */
@Entity
@Table(name = "payment_event_outbox")
class PaymentEventOutboxEntity : PanacheOutboxEntityV2()

@ApplicationScoped
class PaymentEventOutboxRepositoryImpl(clock: Clock) :
    AbstractPanacheOutboxRepository<PaymentEventOutboxEntity>(
        OutboxTableShape("payment_event_outbox"),
        PaymentEventOutboxEntity::class.java,
        clock,
    ),
    PanacheRepository<PaymentEventOutboxEntity> {

    fun persistInTransaction(message: OutboxMessage): Uni<Void> = persist(message.toEntity()).replaceWithVoid()

    private fun OutboxMessage.toEntity() = PaymentEventOutboxEntity().also {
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
}
