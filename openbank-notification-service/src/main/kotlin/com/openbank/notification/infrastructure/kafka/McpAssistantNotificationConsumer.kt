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
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/**
 * Projects party-addressable MCP grant lifecycle events into customer security notices.
 *
 * `McpClientSuspended` and `McpClientUnsuspended` are CLIENT-scoped and carry no party, so they
 * deliberately produce no customer notice and no kill-switch claim. A party-addressable per-grant
 * revoke may still carry `client_kill_switch` or `client_bulk_revoke`; only that record maps to the
 * fixed bank-cause copy. Unknown types fail closed. Synthetic suppression uses the actual Kafka
 * header via [McpNotificationSupport.isSynthetic], never a JSON body property.
 *
 * [NotificationRequest.correlationId] identifies the connection (or a deterministic party-client
 * fallback for old records without one), which lets downstream push coalescing collapse a fan-out
 * of per-account grants without hiding notices from other connections or clients. The durable
 * deduplication key still includes grant and event occurrence, so every suppressed push keeps its
 * own authenticated inbox row. Processing failures propagate to the channel's configured DLQ.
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
    fun consume(record: ConsumerRecord<String, String>): Uni<Void> {
        if (!enabled || McpNotificationSupport.isSynthetic(record)) return Uni.createFrom().voidItem()
        val node = try {
            mapper.readTree(record.value())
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
        val rawClient = node.text("clientId")
        val client = McpNotificationSupport.clientLabel(rawClient)
        val connectionScope = node.canonicalId("connectionId") ?: partyClientScope(partyId, rawClient) ?: return null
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
            correlationId = connectionScope,
            deduplicationKey = UUID.nameUUIDFromBytes(
                "mcp-assistant:v1:${kind.name}:$grantId:$partyId:$occurrence".toByteArray(UTF_8),
            ),
            deepLink = CONNECTIONS_LINK,
            language = McpNotificationSupport.language(node.text("locale")),
        )
    }

    private fun isForMcpClientGrant(node: JsonNode): Boolean =
        node.text("aggregateType") == MCP_CLIENT_GRANT && node.text("granteeType") == MCP_CLIENT

    private fun partyClientScope(partyId: UUID, clientId: String?): UUID? = clientId?.let {
        UUID.nameUUIDFromBytes("mcp-party-client:v1:$partyId:$it".toByteArray(UTF_8))
    }

    private fun variablesFor(kind: Kind, client: String?, reasonCode: String?): Map<String, String> = buildMap {
        client?.let { put("client", it) }
        if (kind != Kind.ACTIVATED) causeOf(kind, reasonCode)?.let { put("cause", it) }
    }

    private enum class Kind { ACTIVATED, REVOKED, EXPIRED, SUSPENDED }

    private companion object {
        const val MCP_CLIENT = "MCP_CLIENT"
        const val MCP_CLIENT_GRANT = "McpClientGrant"
        const val CONNECTIONS_LINK = "openbank://mcp/connections"

        val KIND_BY_EVENT_TYPE = mapOf(
            "McpClientGrantActivated" to Kind.ACTIVATED,
            "McpClientGrantRevoked" to Kind.REVOKED,
            "McpClientGrantExpired" to Kind.EXPIRED,
            "McpClientGrantSuspended" to Kind.SUSPENDED,
        )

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
