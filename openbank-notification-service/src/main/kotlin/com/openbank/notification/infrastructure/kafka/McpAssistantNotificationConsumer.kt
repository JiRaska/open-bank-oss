// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.notification.application.NotificationConsumer
import com.openbank.notification.domain.McpAssistantCopy
import com.openbank.notification.domain.model.NotificationChannel
import com.openbank.notification.domain.model.NotificationRequest
import com.openbank.notification.domain.model.NotificationTemplate
import com.openbank.notification.infrastructure.kafka.McpNotificationSupport.canonicalId
import com.openbank.notification.infrastructure.kafka.McpNotificationSupport.text
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/**
 * Tells the customer when an AI assistant gains, loses or has paused access to their account
 * (ADR-0383 D2, ADR-0384 D2), from the customer-MCP grant lifecycle topic
 * `openbank.delegation.mcp-client-events`.
 *
 * **Why a separate consumer and not `DelegationNotificationConsumer`.** ADR-0384 D2 keeps
 * `MCP_CLIENT` grants off `openbank.delegation.events` on purpose: the party-grant consumers cannot
 * interpret a grant whose grantee is not a party. This is the one consumer written for that class.
 * (The party consumer also drops any record whose `granteeType` is not `PARTY`, as defence in depth.)
 *
 * **Pinned to the contract.** Event names are exactly those of the delegation AsyncAPI channel
 * `mcpClientEvents` (1.8.0): `McpClientGrantActivated` raises CONNECTED; `McpClientGrantRevoked`,
 * `McpClientGrantExpired` and `McpClientGrantSuspended` raise DISCONNECTED with a closed cause.
 * Every other type is ignored without error, notably `McpClientGrantReinstated` and the per-client
 * `McpClientSuspended`/`McpClientUnsuspended` facts (the kill switch suspends a CLIENT, touches no
 * grant and names no party, so it has no customer to tell; a per-grant revoke arrives only on bulk
 * revoke). Unknown fields are ignored. A record that is not `granteeType` MCP_CLIENT, has no
 * canonical grantor, or is flagged synthetic is dropped.
 *
 * **Data minimisation.** Only the allow-listed client id (shape-checked, see
 * [McpNotificationSupport]) and a cause bucket derived from the closed `reasonCode` set reach the
 * text. No capabilities, no key thumbprints, no raw reason strings.
 *
 * **Idempotency.** The dedup key is a pure function of (kind, grant, party, event id), not of the
 * event id, so a redelivered or re-published record produces no second notification.
 *
 * **Failure handling.** A malformed record is a poison pill: logged without its content and
 * swallowed. A processing failure rethrows through the returned `Uni`; the channel's configured
 * `failure-strategy` (application.yaml) decides what the connector then does with the record.
 */
@ApplicationScoped
class McpAssistantNotificationConsumer(
    private val notifications: NotificationConsumer,
    private val mapper: ObjectMapper,
    @ConfigProperty(name = "openbank.notification.mcp-assistant.enabled", defaultValue = "false")
    private val enabled: Boolean,
) {
    private val log = Logger.getLogger(McpAssistantNotificationConsumer::class.java)

    @Incoming("mcp-assistant-events-in")
    @Suppress("TooGenericExceptionCaught")
    fun consume(payload: String): Uni<Void> {
        if (!enabled) return Uni.createFrom().voidItem()
        val node = try {
            mapper.readTree(payload)
        } catch (e: Exception) {
            log.warnf("Dropping unprocessable MCP assistant event (poison pill): %s", e.javaClass.simpleName)
            return Uni.createFrom().voidItem()
        }
        val request = node?.let(::requestFor) ?: return Uni.createFrom().voidItem()
        return notifications.consume(mapper.writeValueAsString(request))
    }

    private fun requestFor(node: JsonNode): NotificationRequest? {
        val kind = KIND_BY_EVENT_TYPE[node.text("eventType")] ?: return null
        if (!isForMcpClientGrant(node)) return null
        val grantId = node.canonicalId("aggregateId") ?: return null
        val partyId = node.canonicalId("grantorPartyId") ?: return null
        val client = McpNotificationSupport.clientLabel(node.text("clientId"))
        // eventId is stable across outbox redeliveries (AsyncAPI `idempotency-key`), and, unlike the
        // grant id alone, tells a second suspension of the same grant from a redelivery of the first.
        val occurrence = node.canonicalId("eventId") ?: grantId
        val connected = kind == Kind.ACTIVATED
        return NotificationRequest(
            partyId = partyId,
            channel = NotificationChannel.PUSH,
            template = if (connected) {
                NotificationTemplate.MCP_ASSISTANT_CONNECTED
            } else {
                NotificationTemplate.MCP_ASSISTANT_DISCONNECTED
            },
            recipient = partyId.toString(),
            variables = variablesFor(kind, client, node.text("reasonCode")),
            correlationId = grantId,
            deduplicationKey = UUID.nameUUIDFromBytes(
                "mcp-assistant:v1:${kind.name}:$grantId:$partyId:$occurrence".toByteArray(UTF_8),
            ),
            deepLink = CONNECTIONS_LINK,
            language = McpNotificationSupport.language(node.text("locale")),
        )
    }

    /** The contract requires `granteeType` = MCP_CLIENT; absent or anything else fails closed. Synthetic is dropped. */
    private fun isForMcpClientGrant(node: JsonNode): Boolean {
        val granteeType = node.text("granteeType")
        return granteeType == MCP_CLIENT && !node.path("synthetic").asBoolean(false)
    }

    private fun variablesFor(kind: Kind, client: String?, reasonCode: String?): Map<String, String> = buildMap {
        client?.let { put("client", it) }
        if (kind != Kind.ACTIVATED) causeOf(kind, reasonCode)?.let { put("cause", it) }
    }

    private enum class Kind { ACTIVATED, REVOKED, EXPIRED, SUSPENDED }

    private companion object {
        const val MCP_CLIENT = "MCP_CLIENT"
        const val CONNECTIONS_LINK = "openbank://mcp/connections"

        /**
         * The exact event names of the producer's contract (delegation AsyncAPI 1.8.0, channel
         * mcpClientEvents). Anything else, including `McpClientGrantReinstated` (access returns
         * silently) and the per-client `McpClientSuspended`/`McpClientUnsuspended` (no party to
         * address; the grants themselves are untouched), is deliberately not a notice.
         */
        val KIND_BY_EVENT_TYPE = mapOf(
            "McpClientGrantActivated" to Kind.ACTIVATED,
            "McpClientGrantRevoked" to Kind.REVOKED,
            "McpClientGrantExpired" to Kind.EXPIRED,
            "McpClientGrantSuspended" to Kind.SUSPENDED,
        )

        /** ADR-0384 D2 closed `reasonCode` set -> the copy bucket; anything else is generic. */
        fun causeOf(kind: Kind, reasonCode: String?): String? = when {
            kind == Kind.EXPIRED -> McpAssistantCopy.CAUSE_EXPIRED
            kind == Kind.SUSPENDED -> McpAssistantCopy.CAUSE_PAUSED
            else -> when (reasonCode) {
                "customer" -> McpAssistantCopy.CAUSE_CUSTOMER
                "operator", "client_kill_switch", "client_bulk_revoke" -> McpAssistantCopy.CAUSE_BANK
                "expiry" -> McpAssistantCopy.CAUSE_EXPIRED
                "family_revoked_reported" -> McpAssistantCopy.CAUSE_SECURITY
                else -> null
            }
        }
    }
}
