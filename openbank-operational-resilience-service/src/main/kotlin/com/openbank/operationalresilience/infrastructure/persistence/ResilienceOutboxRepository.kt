// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.openbank.libs.persistence.outbox.AbstractPanacheOutboxRepository
import com.openbank.libs.persistence.outbox.OutboxTableShape
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock

@ApplicationScoped
class ResilienceOutboxRepository(clock: Clock) :
    AbstractPanacheOutboxRepository<ResilienceOutboxEntity>(
        OutboxTableShape("operational_resilience_outbox"),
        ResilienceOutboxEntity::class.java,
        clock,
    ),
    PanacheRepository<ResilienceOutboxEntity> {
    override val sentRetentionExempt: Boolean = true
}
