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
 * **Tolerant by design.** The producer's schema lands in a separate change, so this reads what
 * ADR-0384 D2 specifies and nothing else, by normalised event-type suffix: `…Activated` raises
 * CONNECTED; `…Revoked`, `…Expired` and `…Suspended` raise DISCONNECTED with a closed cause. Every
 * other type, including the per-client `McpClientSuspended`/`Unsuspended` facts (they carry no
 * party to address) and `…Reinstated`, is ignored without error. Unknown fields are ignored.
 * A record that is not for an `MCP_CLIENT` grantee, has no canonical grantor, or is flagged
 * synthetic is dropped.
 *
 * **Data minimisation.** Only the allow-listed client id (shape-checked, see
 * [McpNotificationSupport]) and a cause bucket derived from the closed `reasonCode` set reach the
 * text. No capabilities, no key thumbprints, no raw reason strings.
 *
 * **Idempotency.** The dedup key is a pure function of (kind, grant, party, revision), not of the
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
        val kind = kindOf(node.text("eventType")) ?: return null
        if (!isForMcpClientGrant(node)) return null
        val grantId = firstId(node, "aggregateId", "grantId") ?: return null
        val partyId = firstId(node, "grantorPartyId", "partyId") ?: return null
        val client = McpNotificationSupport.clientLabel(firstText(node, "granteeClientId", "clientId", "mcpClientId"))
        val revision = node.path("revision").takeIf { it.isIntegralNumber }?.asLong()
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
                "mcp-assistant:v1:${kind.name}:$grantId:$partyId:${revision ?: ""}".toByteArray(UTF_8),
            ),
            deepLink = CONNECTIONS_LINK,
            language = McpNotificationSupport.language(node.text("locale")),
        )
    }

    /** Absent `granteeType` is accepted on this MCP-only topic; any other class, or synthetic traffic, is not. */
    private fun isForMcpClientGrant(node: JsonNode): Boolean {
        val granteeType = node.text("granteeType")
        return (granteeType == null || granteeType == MCP_CLIENT) && !node.path("synthetic").asBoolean(false)
    }

    private fun firstId(node: JsonNode, vararg fields: String): UUID? =
        fields.firstNotNullOfOrNull { node.canonicalId(it) }

    private fun firstText(node: JsonNode, vararg fields: String): String? =
        fields.firstNotNullOfOrNull { node.text(it) }

    private fun variablesFor(kind: Kind, client: String?, reasonCode: String?): Map<String, String> = buildMap {
        client?.let { put("client", it) }
        if (kind != Kind.ACTIVATED) causeOf(kind, reasonCode)?.let { put("cause", it) }
    }

    private enum class Kind { ACTIVATED, REVOKED, EXPIRED, SUSPENDED }

    private companion object {
        const val MCP_CLIENT = "MCP_CLIENT"
        const val CONNECTIONS_LINK = "openbank://mcp/connections"

        /** `McpGrantActivated`, `DelegationRevoked`, `Expired` ... all reduce to their lifecycle suffix. */
        fun kindOf(eventType: String?): Kind? {
            val type = eventType?.lowercase() ?: return null
            // The per-client facts carry no party, and an unsuspend/reinstate restores access
            // silently: neither is a notice this consumer can or should address.
            val restores = type.contains("unsuspend") || type.contains("reinstate")
            if (type.endsWith("clientsuspended") || restores) return null
            return when {
                type.endsWith("activated") -> Kind.ACTIVATED
                type.endsWith("revoked") -> Kind.REVOKED
                type.endsWith("expired") -> Kind.EXPIRED
                type.endsWith("suspended") -> Kind.SUSPENDED
                else -> null
            }
        }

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
