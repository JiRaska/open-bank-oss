// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.ledger.application.port.`in`.RestrictionProjection
import com.openbank.ledger.application.port.`in`.RestrictionProjectionUseCase
import com.openbank.ledger.application.port.out.RestrictionProjectionRepository
import com.openbank.ledger.domain.event.RestrictionProjectedEvent
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionScope
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock

@ApplicationScoped
class RestrictionProjectionService(
    private val repository: RestrictionProjectionRepository,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) : RestrictionProjectionUseCase {
    override suspend fun project(restriction: Restriction): RestrictionProjection {
        val accountId = when (val scope = restriction.identity.scope) {
            is RestrictionScope.Account -> scope.accountId
            is RestrictionScope.Pocket -> scope.accountId
            // Refused loudly, never acknowledged: silently dropping it would be a fail-open.
            is RestrictionScope.Party -> throw IllegalArgumentException(
                "The ledger projects account and pocket scopes only; resolve a party scope to its accounts upstream",
            )
        }
        return repository.project(restriction, accountId) { accountRevision ->
            OutboxMessage(
                aggregateId = restriction.restrictionId,
                eventType = RESTRICTION_PROJECTED,
                payload = objectMapper.writeValueAsString(
                    RestrictionProjectedEvent(
                        aggregateId = restriction.restrictionId,
                        version = accountRevision,
                        occurredAt = clock.instant(),
                        accountId = accountId,
                        restrictionRevision = restriction.revision,
                        disposition = restriction.disposition.name,
                    ),
                ),
            )
        }
    }

    companion object {
        const val RESTRICTION_PROJECTED = "RestrictionProjected"
    }
}
