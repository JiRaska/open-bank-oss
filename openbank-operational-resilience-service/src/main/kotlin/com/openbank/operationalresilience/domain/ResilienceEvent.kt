// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain

import com.fasterxml.jackson.annotation.JsonInclude
import java.util.UUID

/** Wire payload for `openbank.operational-resilience.events`. Field names match the AsyncAPI contract. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ResilienceEvent(
    val schemaVersion: Int,
    val eventId: UUID,
    val eventType: String,
    val aggregateId: UUID,
    val occurredAt: String,
    val actor: String,
    val actorPersonId: String,
    val grantId: UUID? = null,
    val assessmentId: UUID? = null,
    val arrangementId: UUID? = null,
    val revision: Int? = null,
    val entityId: String? = null,
    val establishmentId: String? = null,
    val action: String? = null,
    val proposal: Map<String, Any?>? = null,
    val evaluationId: UUID? = null,
    val scope: Map<String, Any?>? = null,
    val snapshotId: String? = null,
    val asOf: String? = null,
    val resultHash: String? = null,
    val outcomeCount: Int? = null,
) {
    companion object {
        const val EVENT_TYPE = "resilienceEvent"
    }
}
