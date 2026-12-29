// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.consent.application.port.out.ConsentOutboxRepository
import com.openbank.consent.domain.model.Consent
import com.openbank.consent.domain.model.ConsentStatus
import com.openbank.consent.infrastructure.persistence.entity.ConsentEntity
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.PanacheRepository
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped

/** The writes a consent transition is made of. Each joins the transaction its caller has opened. */
@ApplicationScoped
class ConsentWriter(private val outboxRepository: ConsentOutboxRepository, private val objectMapper: ObjectMapper) :
    PanacheRepository<ConsentEntity> {

    /** Retires each consent that is still ACTIVE; one that ended meanwhile keeps its own ending. */
    fun retire(superseded: List<Pair<Consent, DomainEvent>>): Uni<Void> =
        superseded.sortedBy { (old, _) -> old.id }.fold(Uni.createFrom().voidItem()) { chain, (old, oldEvent) ->
            chain.flatMap { moveStatus(old, ConsentStatus.ACTIVE) }.flatMap { moved ->
                if (moved) mergeWithEvent(old, oldEvent).replaceWithVoid() else Uni.createFrom().voidItem()
            }
        }

    fun moveStatus(to: Consent, from: ConsentStatus): Uni<Boolean> =
        update("status = ?1 where id = ?2 and status = ?3", to.status, to.id, from).map { it > 0 }

    fun mergeWithEvent(consent: Consent, event: DomainEvent): Uni<ConsentEntity> = merge(consent).flatMap { merged ->
        enqueue(event).replaceWith(merged)
    }

    fun merge(consent: Consent): Uni<ConsentEntity> =
        Panache.getSession().flatMap { session -> session.merge(ConsentEntity.fromDomain(consent)) }

    fun enqueue(event: DomainEvent): Uni<Void> = outboxRepository.persistInTransaction(outboxMessage(event))

    private fun outboxMessage(event: DomainEvent): OutboxMessage = OutboxMessage(
        aggregateId = event.aggregateId,
        eventType = event.eventType,
        payload = objectMapper.writeValueAsString(event),
        createdAt = event.occurredAt,
    )
}
