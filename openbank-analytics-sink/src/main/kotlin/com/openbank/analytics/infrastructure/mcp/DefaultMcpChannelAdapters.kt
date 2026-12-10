// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.openbank.analytics.application.mcp.McpToolCallRow
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.application.port.out.PartyRefDeriver
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * Default (offline) [PartyRefDeriver]: derives nothing. With this binding the MCP channel cannot
 * ingest at all — [McpIngestPrerequisite] refuses to boot with the channel enabled, and the consumer
 * NACKs as a second fence. A NO_BACKEND sink must not collect party-keyed history (ADR-0384 D3).
 */
@ApplicationScoped
class UnavailablePartyRefDeriver : PartyRefDeriver {
    override val available: Boolean = false

    override suspend fun deriveOrCreate(partyId: String): String? = error("no party-ref key holder in this build")

    override suspend fun deriveExisting(partyId: String): String? = null

    override fun evict(partyId: String) = Unit
}

/**
 * Default [ErasedSubjects]: in memory, so NOT durable — a restart forgets every tombstone. Fine for
 * the offline build (which also cannot derive refs); the ingest guard refuses it for a live channel.
 */
@ApplicationScoped
class InMemoryErasedSubjects : ErasedSubjects {
    private val erased = ConcurrentHashMap.newKeySet<String>()

    override val durable: Boolean = false

    override suspend fun isErased(aggregateType: String, subjectId: String): Boolean =
        erased.contains("${aggregateType.uppercase()}/$subjectId")

    override suspend fun record(aggregateType: String, subjectId: String) {
        erased.add("${aggregateType.uppercase()}/$subjectId")
    }
}

/** Default [McpToolCallSink]: counts and drops. Not durable, so the ingest guard refuses it. */
@ApplicationScoped
class LoggingMcpToolCallSink : McpToolCallSink {
    private val log = Logger.getLogger(LoggingMcpToolCallSink::class.java)

    override val durable: Boolean = false

    override suspend fun write(rows: List<McpToolCallRow>) {
        // Row COUNT only: even pseudonymised, a per-party row does not belong in a log stream.
        log.debugf("mcp tool-call sink (logging): %d row(s)", rows.size)
    }
}
