// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.domain.identifiers.Ids
import java.time.Instant
import java.util.UUID

/**
 * The three customer MCP channel topics analytics-sink ingests (ADR-0384 D3) and what each becomes.
 *
 * - [TOOL_CALLS] -> `silver_mcp_tool_calls`, a dedicated table with a 90-day TTL. Tool-call facts are
 *   ACCESS LOGS under ADR-0118, so they must never reach `bronze_events`, whose 10-year TTL is a floor
 *   that cannot be lowered (ADR-0022 §5).
 * - [CONNECTION_EVENTS] and [PROPOSAL_EVENTS] -> `bronze_events`, as delegation and instruction
 *   records, with the party replaced by its `party_ref` and the body cut down to an allowlist.
 */
object McpChannel {
    const val TOOL_CALLS = "openbank.mcp.customer.tool-calls"
    const val CONNECTION_EVENTS = "openbank.delegation.mcp-client-events"
    const val PROPOSAL_EVENTS = "openbank.delegation.payment-proposal-events"

    val TOPICS: Set<String> = setOf(TOOL_CALLS, CONNECTION_EVENTS, PROPOSAL_EVENTS)

    /**
     * The erasure subject type of the channel pseudonym key. NOT `PARTY`: `RetentionPolicies` files
     * `PARTY` under the KYC legal-obligation hold, so an erasure request for `("PARTY", id)` is
     * REFUSED and would never reach the key — the crypto-shred ADR-0384 D3 depends on could not
     * happen. The channel facts are behavioural data (legitimate interest, erasable), which is what
     * `MCP_PARTY` maps to.
     */
    const val SUBJECT_TYPE = "MCP_PARTY"

    const val CONNECTION_AGGREGATE = "MCP_CONNECTION"
    const val CLIENT_AGGREGATE = "MCP_CLIENT"
    const val PROPOSAL_AGGREGATE = "PAYMENTPROPOSAL"
}

/** One row of `silver_mcp_tool_calls`. Every string column is a closed set or a bounded slug. */
data class McpToolCallRow(
    val eventId: UUID,
    val occurredAt: Instant,
    val ingestedAt: Instant,
    val clientId: String,
    val partyRef: String?,
    val tool: String,
    val capability: String,
    val decision: String,
    val outcome: String,
    val rejectLayer: String,
    val rejectReason: String,
    val latencyMs: Long,
    val responseBytes: Long,
    val pageCount: Long,
    val windowDays: Long,
    val synthetic: Boolean,
    val schemaVersion: Int,
)

/**
 * Pure mapping from a channel event to what is stored. No I/O, so every data-minimisation and
 * cardinality rule here is unit-testable without a broker, a warehouse or a key holder.
 */
object McpChannelProjection {

    /** Value used for anything outside a closed set. Never the raw value. */
    const val OTHER = "other"
    const val NONE = "none"

    private val SLUG = Regex("^[a-z][a-z0-9_.:-]{0,63}$")

    val DECISIONS: Set<String> = setOf("allow", "deny")

    /** `ToolCallFactV1.outcome` (#17985), lower-cased; `error`/`rejected` kept for the ADR-0384 D1 shape. */
    val OUTCOMES: Set<String> = setOf("success", "denied", "unavailable", "downstream_rejected", "error", "rejected")

    /** Outcomes that are a refusal of the call, from which `decision` is derived when the fact has none. */
    private val DENYING_OUTCOMES = setOf("denied", "downstream_rejected", "rejected")

    /**
     * `ToolCallFactV1.reason` -> the D1 layer it belongs to, used when the fact names no layer. A
     * reason outside the map leaves the layer `other`, never a guess.
     */
    private val LAYER_OF_REASON = mapOf(
        "no_party" to "grant",
        "grant_lookup_unavailable" to "grant",
        "refused" to "policy",
        "refused_unavailable" to "policy",
        "downstream_rejected" to "downstream",
    )

    /** ADR-0384 D1 reject layers. */
    val REJECT_LAYERS: Set<String> = setOf("edge_unauth", "token", "dpop", "grant", "throttle", "policy", "downstream")

    /** ADR-0384 D1 reject reasons, the union of every layer's fixed enum. */
    val REJECT_REASONS: Set<String> = setOf(
        "missing", "bad_sig", "htu_mismatch", "ath_mismatch", "stale_iat", "replay", "jkt_mismatch",
        "nonce_required", "replay_store_unavailable", "unauth_bucket", "party_client_bucket", "party_daily",
        "concurrency", "downstream_budget", "circuit_open", "revoked_grant", "expired", "scope", "capability",
        "suspended_client", "denied", "timeout", "unavailable",
        // ToolCallFactV1.reason (#17985)
        "no_party", "grant_lookup_unavailable", "refused", "refused_unavailable", "downstream_rejected",
    )

    /** Hard ceilings so one malformed or hostile producer value cannot blow up an aggregate. */
    private const val MAX_LATENCY_MS = 600_000L
    private const val MAX_RESPONSE_BYTES = 64L * 1024 * 1024
    private const val MAX_PAGES = 10_000L
    private const val MAX_WINDOW_DAYS = 3_660L

    /** Body keys that may name the party. Every one is removed; the ref replaces them as `partyRef`. */
    val PARTY_KEYS: Set<String> = setOf("partyId", "grantorPartyId", "customerPartyId", "ownerPartyId")

    /**
     * Allowlists, not denylists: a field a producer adds later is DROPPED until someone decides it
     * belongs in a 10-year log. Notably absent: the amount and `payloadSha256` (a hash of an
     * instruction that contains the payee IBAN and reference), `executedPaymentId` (a join key to
     * the party's payment), and any token thumbprint other than the producer-keyed `jktRef`.
     */
    private val PROPOSAL_FIELDS = setOf(
        "eventId", "eventType", "aggregateId", "aggregateType", "occurredAt", "schemaVersion", "version",
        "status", "revision", "operationType", "currency", "grantId", "mcpClientId", "expiresAt",
    )
    private val CONNECTION_FIELDS = setOf(
        "eventId", "eventType", "aggregateId", "aggregateType", "occurredAt", "schemaVersion", "version",
        "grantId", "connectionId", "clientId", "mcpClientId", "granteeType", "capabilities", "expiresAt",
        "reasonCode", "jktRef", "suspensionRevision",
        // NOT resourceId/resourceType: the granted resource is the party's account, a join key back to them.
    )

    /**
     * The ONE canonical form of a party id for this channel: `UUID.fromString(id).toString()`
     * (lower-case, hyphenated). The tombstone, the ref cache and the Vault key name all key on it, so
     * an erasure in one spelling and an ingest in another cannot address two different keys. `null`
     * for anything that is not a UUID — the caller quarantines.
     */
    fun canonicalPartyId(raw: String): String? = runCatching { UUID.fromString(raw).toString() }.getOrNull()
        ?.takeIf { it.equals(raw, ignoreCase = true) }

    /** The raw party id a channel event names, if any. */
    fun rawPartyId(node: JsonNode): String? =
        PARTY_KEYS.firstNotNullOfOrNull { k -> node[k]?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() } }

    /** Normalises a `mcp.customer.tool-call.v1` fact. Every string is folded into its closed set. */
    fun toolCall(node: JsonNode, partyRef: String?, synthetic: Boolean, now: Instant): McpToolCallRow {
        val outcome = closed(node["outcome"], OUTCOMES)
        val reason = closedOrNone(node["rejectReason"] ?: node["reason"], REJECT_REASONS)
        val layer = closedOrNone(node["rejectLayer"], REJECT_LAYERS)
            .let { if (it == NONE && reason != NONE) LAYER_OF_REASON[reason] ?: OTHER else it }
        val decision = node["decision"]?.let { closed(it, DECISIONS) }
            ?: if (outcome in DENYING_OUTCOMES) "deny" else "allow"
        return toolCallRow(node, partyRef, synthetic, now, outcome, reason, layer, decision)
    }

    @Suppress("LongParameterList")
    private fun toolCallRow(
        node: JsonNode,
        partyRef: String?,
        synthetic: Boolean,
        now: Instant,
        outcome: String,
        reason: String,
        layer: String,
        decision: String,
    ): McpToolCallRow = McpToolCallRow(
        eventId = node["eventId"]?.asText()?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: Ids.newId(),
        occurredAt = node["occurredAt"]?.asText()?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: now,
        ingestedAt = now,
        clientId = slug(node["clientId"]),
        partyRef = partyRef,
        tool = slug(node["tool"]),
        capability = slug(node["capability"]),
        decision = decision,
        outcome = outcome,
        rejectLayer = layer,
        rejectReason = reason,
        latencyMs = bounded(node["latencyMs"], MAX_LATENCY_MS),
        responseBytes = bounded(node["responseBytes"], MAX_RESPONSE_BYTES),
        pageCount = bounded(node["pageCount"], MAX_PAGES),
        windowDays = bounded(node["windowDays"], MAX_WINDOW_DAYS),
        // ADR-0252 fail-to-real: tainted if EITHER the transport header or the fact says so.
        synthetic = synthetic || node["synthetic"]?.asBoolean() == true,
        schemaVersion = node["schemaVersion"]?.asInt() ?: 1,
    )

    /**
     * The bronze body for a lifecycle or proposal event: allowlisted fields plus `partyRef` (JSON null
     * for an erased party). Aggregate type is pinned per topic so the silver views never depend on a
     * producer's spelling.
     */
    fun minimisedBody(topic: String, node: JsonNode, partyRef: String?): ObjectNode {
        val allow = if (topic == McpChannel.PROPOSAL_EVENTS) PROPOSAL_FIELDS else CONNECTION_FIELDS
        val out = JsonNodeFactory.instance.objectNode()
        node.fieldNames().asSequence().filter { it in allow }.forEach { out.set<JsonNode>(it, node[it]) }
        out.put("aggregateType", aggregateTypeFor(topic, node))
        if (!out.has("aggregateId")) node["grantId"]?.let { out.set<JsonNode>("aggregateId", it) }
        if (partyRef == null) out.putNull("partyRef") else out.put("partyRef", partyRef)
        return out
    }

    /**
     * `McpClient` (#17995 `mcpClientSuspensionEvent`) is per-client; everything else on the topic is a
     * grant (`McpClientGrant`). NOT a prefix test on the event type: `McpClientGrantActivated` also
     * starts with `McpClient`, and would file every connection as a client suspension.
     */
    private fun aggregateTypeFor(topic: String, node: JsonNode): String = when {
        topic == McpChannel.PROPOSAL_EVENTS -> McpChannel.PROPOSAL_AGGREGATE
        node["aggregateType"]?.asText() == "McpClient" ||
            node["eventType"]?.asText() in CLIENT_EVENT_TYPES -> McpChannel.CLIENT_AGGREGATE
        else -> McpChannel.CONNECTION_AGGREGATE
    }

    private val CLIENT_EVENT_TYPES = setOf("McpClientSuspended", "McpClientUnsuspended")

    private fun slug(n: JsonNode?): String {
        val v = n?.takeIf { it.isTextual }?.asText()?.lowercase() ?: return NONE
        return if (SLUG.matches(v)) v else OTHER
    }

    private fun closed(n: JsonNode?, set: Set<String>): String {
        val v = n?.takeIf { it.isTextual }?.asText()?.lowercase() ?: return OTHER
        return if (v in set) v else OTHER
    }

    private fun closedOrNone(n: JsonNode?, set: Set<String>): String {
        val blank = n?.takeUnless { it.isNull }?.let { it.isTextual && it.asText().isBlank() } ?: true
        return if (blank) NONE else closed(n, set)
    }

    private fun bounded(n: JsonNode?, max: Long): Long = n?.takeIf { it.isNumber }?.asLong()?.coerceIn(0L, max) ?: 0L
}
