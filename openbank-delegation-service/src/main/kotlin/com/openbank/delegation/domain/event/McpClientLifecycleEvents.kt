// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.libs.domain.event.DomainEvent
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/*
 * ADR-0384 D2 — MCP_CLIENT connection lifecycle, published on `openbank.delegation.mcp-client-events`
 * and NEVER on `openbank.delegation.events` (whose schema and Pacts assume a PARTY grantee).
 * Schema version 1, documented in openbank-contracts/openbank-delegation-service/asyncapi.yaml
 * (`mcpClientLifecycleEvent`). One class per event type so each literal is owned by the class whose
 * properties are on the wire.
 *
 * Data-minimised: the raw DPoP thumbprint never leaves the grant row; [McpClientGrantFacts.jktRef]
 * is an HMAC under a delegation-service key (null for hosted connections, which have no key, or
 * when no key is configured — never an unkeyed hash). No account number, name or free text.
 * The grantor party id is raw on this in-cluster topic; the warehouse pseudonymises it (D3).
 */

/** Closed revocation reason set (ADR-0384 D2). Wire values are lower-case. */
enum class McpRevocationReason(val wire: String) {
    CUSTOMER("customer"),
    OPERATOR("operator"),
    CLIENT_KILL_SWITCH("client_kill_switch"),
    CLIENT_BULK_REVOKE("client_bulk_revoke"),
    EXPIRY("expiry"),

    /** Reported by the realm when a refresh-token family is revoked (#16608); no producer yet. */
    FAMILY_REVOKED_REPORTED("family_revoked_reported"),
}

/** Flat fields shared by every grant-scoped lifecycle event. */
data class McpClientGrantFacts(
    val grantId: UUID,
    val connectionId: UUID?,
    val grantorPartyId: UUID,
    val clientId: String,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val expiresAt: OffsetDateTime?,
    val jktRef: String?,
)

object McpClientLifecycleEvents {
    const val SCHEMA_VERSION = 1L
    const val GRANTEE_TYPE = "MCP_CLIENT"

    val EVENT_TYPES: Set<String> = setOf(
        McpClientGrantActivated.EVENT_TYPE,
        McpClientGrantRevoked.EVENT_TYPE,
        McpClientGrantExpired.EVENT_TYPE,
        McpClientGrantSuspended.EVENT_TYPE,
        McpClientGrantReinstated.EVENT_TYPE,
        McpClientSuspended.EVENT_TYPE,
        McpClientUnsuspended.EVENT_TYPE,
        McpOperatorActionRecorded.EVENT_TYPE,
    )

    /** Stable aggregate id for client-scoped facts, so they partition together. */
    fun clientAggregateId(clientId: String): UUID =
        UUID.nameUUIDFromBytes("mcp-client:$clientId".toByteArray(StandardCharsets.UTF_8))
}

data class McpClientGrantActivated(
    override val aggregateId: UUID,
    val connectionId: UUID?,
    val grantorPartyId: UUID,
    val clientId: String,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val expiresAt: OffsetDateTime?,
    val jktRef: String?,
    override val occurredAt: Instant,
    val granteeType: String = McpClientLifecycleEvents.GRANTEE_TYPE,
) : DomainEvent(occurredAt) {
    constructor(facts: McpClientGrantFacts, at: Instant) : this(
        facts.grantId, facts.connectionId, facts.grantorPartyId, facts.clientId, facts.resourceType,
        facts.resourceId, facts.capabilities, facts.expiresAt, facts.jktRef, at,
    )

    override val aggregateType = "McpClientGrant"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientGrantActivated"
    }
}

data class McpClientGrantRevoked(
    override val aggregateId: UUID,
    val connectionId: UUID?,
    val grantorPartyId: UUID,
    val clientId: String,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val expiresAt: OffsetDateTime?,
    val jktRef: String?,
    val reasonCode: String,
    override val occurredAt: Instant,
    val granteeType: String = McpClientLifecycleEvents.GRANTEE_TYPE,
) : DomainEvent(occurredAt) {
    constructor(facts: McpClientGrantFacts, reason: McpRevocationReason, at: Instant) : this(
        facts.grantId, facts.connectionId, facts.grantorPartyId, facts.clientId, facts.resourceType,
        facts.resourceId, facts.capabilities, facts.expiresAt, facts.jktRef, reason.wire, at,
    )

    override val aggregateType = "McpClientGrant"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientGrantRevoked"
    }
}

data class McpClientGrantExpired(
    override val aggregateId: UUID,
    val connectionId: UUID?,
    val grantorPartyId: UUID,
    val clientId: String,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val expiresAt: OffsetDateTime?,
    val jktRef: String?,
    override val occurredAt: Instant,
    val reasonCode: String = McpRevocationReason.EXPIRY.wire,
    val granteeType: String = McpClientLifecycleEvents.GRANTEE_TYPE,
) : DomainEvent(occurredAt) {
    constructor(facts: McpClientGrantFacts, at: Instant) : this(
        facts.grantId, facts.connectionId, facts.grantorPartyId, facts.clientId, facts.resourceType,
        facts.resourceId, facts.capabilities, facts.expiresAt, facts.jktRef, at,
    )

    override val aggregateType = "McpClientGrant"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientGrantExpired"
    }
}

data class McpClientGrantSuspended(
    override val aggregateId: UUID,
    val connectionId: UUID?,
    val grantorPartyId: UUID,
    val clientId: String,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val expiresAt: OffsetDateTime?,
    val jktRef: String?,
    override val occurredAt: Instant,
    val granteeType: String = McpClientLifecycleEvents.GRANTEE_TYPE,
) : DomainEvent(occurredAt) {
    constructor(facts: McpClientGrantFacts, at: Instant) : this(
        facts.grantId, facts.connectionId, facts.grantorPartyId, facts.clientId, facts.resourceType,
        facts.resourceId, facts.capabilities, facts.expiresAt, facts.jktRef, at,
    )

    override val aggregateType = "McpClientGrant"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientGrantSuspended"
    }
}

data class McpClientGrantReinstated(
    override val aggregateId: UUID,
    val connectionId: UUID?,
    val grantorPartyId: UUID,
    val clientId: String,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val expiresAt: OffsetDateTime?,
    val jktRef: String?,
    override val occurredAt: Instant,
    val granteeType: String = McpClientLifecycleEvents.GRANTEE_TYPE,
) : DomainEvent(occurredAt) {
    constructor(facts: McpClientGrantFacts, at: Instant) : this(
        facts.grantId, facts.connectionId, facts.grantorPartyId, facts.clientId, facts.resourceType,
        facts.resourceId, facts.capabilities, facts.expiresAt, facts.jktRef, at,
    )

    override val aggregateType = "McpClientGrant"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientGrantReinstated"
    }
}

/** Client-scoped kill switch engaged. Carries no actor id: the audit event is the who-record. */
data class McpClientSuspended(
    val clientId: String,
    val suspensionRevision: Long,
    val reasonCode: String,
    override val occurredAt: Instant,
) : DomainEvent(occurredAt) {
    override val aggregateId: UUID = McpClientLifecycleEvents.clientAggregateId(clientId)
    override val aggregateType = "McpClient"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientSuspended"
    }
}

data class McpClientUnsuspended(
    val clientId: String,
    val suspensionRevision: Long,
    val reasonCode: String,
    override val occurredAt: Instant,
) : DomainEvent(occurredAt) {
    override val aggregateId: UUID = McpClientLifecycleEvents.clientAggregateId(clientId)
    override val aggregateType = "McpClient"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpClientUnsuspended"
    }
}

/**
 * ADR-0384 D4: the audit record of one operator action, written to the outbox IN THE SAME
 * TRANSACTION as the change it describes, so a change without its record cannot commit. audit-service
 * reads it from this topic. [actor] is the staff principal name; no customer data and no free text.
 */
data class McpOperatorActionRecorded(
    val operation: String,
    val actor: String,
    val clientId: String?,
    val connectionId: UUID?,
    val approvalId: UUID?,
    val reviewId: UUID?,
    val reasonCode: String?,
    val outcome: String,
    override val occurredAt: Instant,
) : DomainEvent(occurredAt) {
    override val aggregateId: UUID =
        clientId?.let { McpClientLifecycleEvents.clientAggregateId(it) }
            ?: requireNotNull(connectionId) { "an operator action names a client or a connection" }
    override val aggregateType = "McpOperatorAction"
    override val eventType = EVENT_TYPE
    override val version = McpClientLifecycleEvents.SCHEMA_VERSION

    companion object {
        const val EVENT_TYPE = "McpOperatorActionRecorded"
    }
}
