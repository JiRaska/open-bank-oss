// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** Topics and fixed aggregate names for the customer MCP warehouse projection (ADR-0384 D3). */
object McpChannel {
    const val TOOL_CALLS = "openbank.mcp.customer.tool-calls"
    const val CONNECTION_EVENTS = "openbank.delegation.mcp-client-events"
    const val PROPOSAL_EVENTS = "openbank.delegation.payment-proposal-events"

    val TOPICS: Set<String> = setOf(TOOL_CALLS, CONNECTION_EVENTS, PROPOSAL_EVENTS)

    /** Behavioural and erasable, unlike PARTY, which is under the KYC legal hold. */
    const val SUBJECT_TYPE = "MCP_PARTY"
    const val CONNECTION_AGGREGATE = "MCP_CONNECTION"
    const val CLIENT_AGGREGATE = "MCP_CLIENT"
    const val PROPOSAL_AGGREGATE = "PAYMENTPROPOSAL"
}

/** One row of silver_mcp_tool_calls. It has no prompt, response, token or instruction field. */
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
    val synthetic: Boolean,
    val schemaVersion: Int,
)

/** Pure, strict mapping of the three channel topics to their minimised warehouse representation. */
object McpChannelProjection {
    const val OTHER = "other"
    const val NONE = "none"

    private val SLUG = Regex("^[a-z][a-z0-9_.:-]{0,63}$")
    private val OUTCOMES = setOf("SUCCESS", "DENIED", "UNAVAILABLE", "DOWNSTREAM_REJECTED")
    private val REASONS = setOf(
        "NO_PARTY",
        "GRANT_LOOKUP_UNAVAILABLE",
        "REFUSED",
        "REFUSED_UNAVAILABLE",
        "DOWNSTREAM_REJECTED",
    )
    private val LAYER_OF_REASON = mapOf(
        "NO_PARTY" to "grant",
        "GRANT_LOOKUP_UNAVAILABLE" to "grant",
        "REFUSED" to "policy",
        "REFUSED_UNAVAILABLE" to "policy",
        "DOWNSTREAM_REJECTED" to "downstream",
    )

    /** Exactly ToolCallFactV1 (#18421): no fields from superseded consumer drafts are accepted. */
    val TOOL_CALL_FIELDS: Set<String> = setOf(
        "schemaVersion", "eventId", "occurredAt", "channel", "clientId", "partyId", "tool",
        "capability", "outcome", "reason", "latencyMs", "responseBytes", "synthetic",
    )

    val PARTY_KEYS: Set<String> = setOf("partyId", "grantorPartyId", "customerPartyId", "ownerPartyId")

    private val PROPOSAL_FIELDS = setOf(
        "eventId", "eventType", "aggregateId", "aggregateType", "occurredAt", "schemaVersion", "version",
        "status", "revision", "operationType", "currency", "grantId", "mcpClientId", "expiresAt",
    )
    private val CONNECTION_FIELDS = setOf(
        "eventId", "eventType", "aggregateId", "aggregateType", "occurredAt", "schemaVersion", "version",
        "grantId", "connectionId", "clientId", "mcpClientId", "granteeType", "capabilities", "expiresAt",
        "reasonCode", "jktRef", "suspensionRevision",
    )
    private val CLIENT_EVENT_TYPES = setOf("McpClientSuspended", "McpClientUnsuspended")

    /** The only party-id spelling used by tombstones, cache entries and Vault keys. */
    fun canonicalPartyId(raw: String): String? = runCatching { UUID.fromString(raw).toString() }.getOrNull()
        ?.takeIf { it.equals(raw, ignoreCase = true) }

    fun rawPartyId(node: JsonNode): String? = PARTY_KEYS.firstNotNullOfOrNull { key ->
        node[key]?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }
    }

    /**
     * Validates every required wire field and rejects every additional one. In particular this never
     * invents an event id or event time: malformed facts are deterministic quarantine candidates.
     */
    fun validateToolCall(node: JsonNode) {
        val actual = node.fieldNames().asSequence().toSet()
        require(actual == TOOL_CALL_FIELDS) { "tool-call v1 requires exactly its 13 declared fields" }
        require(node["schemaVersion"].isInt && node["schemaVersion"].intValue() == 1) { "unsupported schemaVersion" }
        require(node["channel"].isTextual && node["channel"].textValue() == "customer") { "wrong channel" }
        require(node["eventId"].isTextual) { "eventId must be a UUID string" }
        UUID.fromString(node["eventId"].textValue())
        require(node["occurredAt"].isTextual) { "occurredAt must be a date-time string" }
        Instant.parse(node["occurredAt"].textValue())
        require(node["clientId"].isTextual && node["tool"].isTextual) { "clientId and tool must be strings" }
        require(node["capability"].isNull || node["capability"].isTextual) { "capability must be string or null" }
        require(node["partyId"].isNull || node["partyId"].isTextual) { "partyId must be string or null" }
        require(node["outcome"].isTextual && node["outcome"].textValue() in OUTCOMES) { "unknown outcome" }
        require(node["reason"].isNull || (node["reason"].isTextual && node["reason"].textValue() in REASONS)) {
            "unknown reason"
        }
        requireNonNegativeInteger(node["latencyMs"])
        requireNonNegativeInteger(node["responseBytes"])
        require(node["synthetic"].isBoolean) { "synthetic must be boolean" }
    }

    private fun requireNonNegativeInteger(node: JsonNode?) {
        require(node != null && node.isIntegralNumber && node.canConvertToLong() && node.longValue() >= 0) {
            "latencyMs and responseBytes must be non-negative integers"
        }
    }

    fun toolCall(node: JsonNode, partyRef: String?, synthetic: Boolean, now: Instant): McpToolCallRow {
        validateToolCall(node)
        val outcome = node["outcome"].textValue()
        val reason = node["reason"].takeUnless { it.isNull }?.textValue()
        return McpToolCallRow(
            eventId = UUID.fromString(node["eventId"].textValue()),
            occurredAt = Instant.parse(node["occurredAt"].textValue()),
            ingestedAt = now,
            clientId = slug(node["clientId"]),
            partyRef = partyRef,
            tool = slug(node["tool"]),
            capability = node["capability"].takeUnless { it.isNull }?.let(::slug) ?: NONE,
            decision = if (outcome == "SUCCESS") "allow" else "deny",
            outcome = outcome.lowercase(),
            rejectLayer = reason?.let(LAYER_OF_REASON::get) ?: NONE,
            rejectReason = reason?.lowercase() ?: NONE,
            latencyMs = node["latencyMs"].longValue(),
            responseBytes = node["responseBytes"].longValue(),
            synthetic = synthetic || node["synthetic"].booleanValue(),
            schemaVersion = 1,
        )
    }

    /** Allowlist only: amount, instruction hashes, payment/resource ids and unknown future fields are dropped. */
    fun minimisedBody(topic: String, node: JsonNode, partyRef: String?): ObjectNode {
        val allow = if (topic == McpChannel.PROPOSAL_EVENTS) PROPOSAL_FIELDS else CONNECTION_FIELDS
        val out = JsonNodeFactory.instance.objectNode()
        node.fieldNames().asSequence().filter { it in allow }.forEach { out.set<JsonNode>(it, node[it]) }
        out.put("aggregateType", aggregateTypeFor(topic, node))
        if (!out.has("aggregateId")) node["grantId"]?.let { out.set<JsonNode>("aggregateId", it) }
        if (partyRef == null) out.putNull("partyRef") else out.put("partyRef", partyRef)
        return out
    }

    private fun aggregateTypeFor(topic: String, node: JsonNode): String = when {
        topic == McpChannel.PROPOSAL_EVENTS -> McpChannel.PROPOSAL_AGGREGATE
        node["aggregateType"]?.asText() == "McpClient" || node["eventType"]?.asText() in CLIENT_EVENT_TYPES ->
            McpChannel.CLIENT_AGGREGATE
        else -> McpChannel.CONNECTION_AGGREGATE
    }

    private fun slug(node: JsonNode): String {
        val value = node.asText().lowercase()
        return if (SLUG.matches(value)) value else OTHER
    }
}
