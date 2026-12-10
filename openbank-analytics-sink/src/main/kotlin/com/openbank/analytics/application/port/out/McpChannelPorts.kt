// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.port.out

import com.openbank.analytics.application.mcp.McpToolCallRow

/**
 * Derives the keyed party pseudonym (`party_ref`) for the customer MCP channel (ADR-0384 D3).
 *
 * `party_ref = HMAC-SHA-256(key = <prefix>-mcp_party-<partyId>, input = partyId)`, computed by the
 * key holder; the key material never leaves it. One key per party is what makes erasure a
 * crypto-shred: destroying that party's key leaves every stored ref permanently unlinkable, while
 * the aggregates built on the refs stay countable.
 *
 * analytics-sink is the ONLY holder of these keys. Nothing else in the fleet computes a `party_ref`.
 */
interface PartyRefDeriver {

    /**
     * Whether this binding can derive refs at all. The default binding cannot, and the MCP channel
     * then refuses to ingest (ADR-0384 D3 prerequisite: a sink that cannot crypto-shred must not
     * start collecting party-keyed channel history). Same shape as [CryptoErasure.performsErasure].
     */
    val available: Boolean

    /**
     * INGEST path: the ref for [partyId], creating the party's key on first use. Returns `null` for
     * an erased party — its events are still counted, linked to nothing — and never re-creates a key
     * for one.
     */
    suspend fun deriveOrCreate(partyId: String): String?

    /** DERIVE-ONLY path: the ref if the key exists and the party is not erased, else `null`. Never creates a key. */
    suspend fun deriveExisting(partyId: String): String?

    /** Drops any cached ref for [partyId]. The erasure path calls this BEFORE it destroys the key. */
    fun evict(partyId: String)
}

/**
 * The `erased_subjects` compliance tombstone (ADR-0384 D3): the record that a subject's analytics
 * pseudonym key was destroyed. Read-through with no cache on every key creation, so an erased party
 * can never be keyed again.
 */
interface ErasedSubjects {
    /** Whether this binding survives a restart. The MCP ingest prerequisite guard requires `true`. */
    val durable: Boolean

    suspend fun isErased(aggregateType: String, subjectId: String): Boolean

    /** Written BEFORE the key is destroyed, so no window exists in which the key is gone and the tombstone is not. */
    suspend fun record(aggregateType: String, subjectId: String)
}

/** Writes customer MCP tool-call facts to `silver_mcp_tool_calls` (90-day access-log class, NOT bronze). */
interface McpToolCallSink {
    /** Whether this binding persists rows. The MCP ingest prerequisite guard requires `true`. */
    val durable: Boolean

    suspend fun write(rows: List<McpToolCallRow>)
}
