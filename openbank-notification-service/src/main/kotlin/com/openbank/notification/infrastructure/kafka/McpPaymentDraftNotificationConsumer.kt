// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.notification.application.NotificationConsumer
import com.openbank.notification.infrastructure.kafka.McpNotificationSupport.canonicalId
import com.openbank.notification.infrastructure.kafka.McpNotificationSupport.text
import com.openbank.notification.domain.model.MobileDeepLink
import com.openbank.notification.domain.model.NotificationChannel
import com.openbank.notification.domain.model.NotificationRequest
import com.openbank.notification.domain.model.NotificationTemplate
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Incoming
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Projects a committed proposal (created, expired) into the authenticated app review flow.
 *
 * Idempotent by construction: the dedup key is a pure function of (kind, proposal, party), never of
 * the event id, so a redelivered or re-published event cannot notify twice. Created-push spam is
 * bounded downstream by the 15-minute per-party coalescing in `NotificationConsumer` (ADR-0383 D6).
 * Approved/Rejected/Executed are deliberately silent here: the customer just did those themselves.
 */
@ApplicationScoped
class McpPaymentDraftNotificationConsumer(
    private val notifications: NotificationConsumer,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.notification.mcp-payment-draft.enabled", defaultValue = "false")
    private val enabled: Boolean,
) {
    @Incoming("mcp-payment-proposal-events-in")
    fun consume(payload: String): Uni<Void> {
        if (!enabled) return Uni.createFrom().voidItem()
        val event = runCatching { mapper.readTree(payload) }.getOrNull()
        val request = event?.let(::notificationFor) ?: return Uni.createFrom().voidItem()
        return Uni.createFrom().deferred { notifications.consume(mapper.writeValueAsString(request)) }
            .onFailure().retry().atMost(RETRY_ATTEMPTS)
    }

    private fun notificationFor(event: JsonNode): NotificationRequest? {
        if (event.text("aggregateType") != "PaymentProposal") return null
        return when (event.text("eventType")) {
            "PaymentProposalCreated" -> if (event.text("status") == "PENDING") created(event) else null
            "PaymentProposalExpired" -> if (event.text("status") == "EXPIRED") expired(event) else null
            else -> null
        }
    }

    private fun created(event: JsonNode): NotificationRequest? {
        val proposalId = event.canonicalId("aggregateId") ?: return null
        val partyId = event.canonicalId("partyId") ?: return null
        val expiry = runCatching { OffsetDateTime.parse(event.text("expiresAt")).toInstant() }.getOrNull()
        if (expiry == null || !expiry.isAfter(clock.instant())) return null
        return request(event, proposalId, partyId, NotificationTemplate.MCP_PAYMENT_DRAFT, "mcp-payment-draft")
    }

    /** The proposal lapsed unapproved. Sent once per proposal; redelivery is absorbed by the dedup key. */
    private fun expired(event: JsonNode): NotificationRequest? {
        val proposalId = event.canonicalId("aggregateId") ?: return null
        val partyId = event.canonicalId("partyId") ?: return null
        return request(event, proposalId, partyId, NotificationTemplate.MCP_PROPOSAL_EXPIRED, "mcp-proposal-expired")
    }

    private fun request(
        event: JsonNode,
        proposalId: UUID,
        partyId: UUID,
        template: NotificationTemplate,
        keyScope: String,
    ): NotificationRequest {
        val language = McpNotificationSupport.language(event.text("locale"))
        // Variables reach the INBOX body only (the push is generic, ADR-0135 §3) and each is
        // validated against a closed shape; one that does not fit is omitted, not rendered.
        val amount = McpNotificationSupport.amount(event.text("amount"), language)
        val currency = McpNotificationSupport.currency(event.text("currency"))
        val client = McpNotificationSupport.clientLabel(event.text("mcpClientId"))
        val variables = buildMap {
            if (amount != null && currency != null) {
                put("amount", amount)
                put("currency", currency)
            }
            client?.let { put("client", it) }
        }
        return NotificationRequest(
            partyId = partyId,
            channel = NotificationChannel.PUSH,
            template = template,
            recipient = partyId.toString(),
            variables = variables,
            correlationId = proposalId,
            deduplicationKey = UUID.nameUUIDFromBytes("$keyScope:v1:$proposalId:$partyId".toByteArray(UTF_8)),
            deepLink = MobileDeepLink.mcpPaymentDraft(proposalId),
            language = language,
        )
    }

    private companion object {
        const val RETRY_ATTEMPTS = 2L
    }
}
