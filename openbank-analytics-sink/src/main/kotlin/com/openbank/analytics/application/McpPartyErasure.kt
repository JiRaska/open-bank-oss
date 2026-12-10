// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.openbank.analytics.application.mcp.McpChannel
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.util.UUID

/**
 * Plugs the customer MCP channel pseudonym into the fleet's erasure mechanism (ADR-0384 D3,
 * ADR-0118): party-service's `PARTY_ERASED` on `openbank.party.events`, which analytics-sink
 * already consumes, becomes an [ErasureService] request for `(MCP_PARTY, partyId)` — the subject
 * type whose key the channel ingest creates. No second erasure path, no new topic.
 */
@ApplicationScoped
class McpPartyErasure {

    @Inject lateinit var erasureService: ErasureService

    private val log = Logger.getLogger(McpPartyErasure::class.java)

    /** Throws on a backend failure, so the caller NACKs and the erasure is retried rather than lost. */
    suspend fun onPartyErased(partyId: String?): ErasureDecision? {
        val id = partyId?.let { runCatching { UUID.fromString(it).toString() }.getOrNull() }
        if (id == null) {
            // Never the value: a malformed id on an erasure event is still the subject's identifier.
            log.warnf(
                "PARTY_ERASED without a valid partyId (%d chars); no MCP pseudonym to shred",
                partyId?.length ?: 0,
            )
            return null
        }
        return erasureService.erase(McpChannel.SUBJECT_TYPE, id, REQUESTED_BY)
    }

    companion object {
        const val PARTY_ERASED = "PARTY_ERASED"

        /** The ONLY topic a PARTY_ERASED is honoured from (party-service's outbox topic). */
        const val PARTY_EVENTS_TOPIC = "openbank.party.events"
        const val REQUESTED_BY = "party-service:PARTY_ERASED"
    }
}
