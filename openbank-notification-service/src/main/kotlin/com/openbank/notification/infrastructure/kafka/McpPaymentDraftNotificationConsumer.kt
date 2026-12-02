// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.openbank.notification.application.NotificationConsumer
import com.openbank.notification.domain.model.MobileDeepLink
import com.openbank.notification.domain.model.NotificationChannel
import com.openbank.notification.domain.model.NotificationLanguage
import com.openbank.notification.domain.model.NotificationRequest
import com.openbank.notification.domain.model.NotificationTemplate
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Incoming
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** Projects a committed pending proposal into the existing authenticated app review flow. */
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
        if (event.path("eventType").stringValueOpt().orElse(null) != "PaymentProposalCreated" ||
            event.path("aggregateType").stringValueOpt().orElse(null) != "PaymentProposal" ||
            event.path("status").stringValueOpt().orElse(null) != "PENDING"
        ) {
            return null
        }

        val proposalId = event.canonicalId("aggregateId") ?: return null
        val partyId = event.canonicalId("partyId") ?: return null
        val expiry = runCatching {
            OffsetDateTime.parse(event.path("expiresAt").stringValueOpt().orElse(null)).toInstant()
        }.getOrNull()
        if (expiry == null || !expiry.isAfter(clock.instant())) return null

        val language = when (event.path("locale").stringValueOpt().orElse(null)) {
            "en" -> NotificationLanguage.EN
            else -> NotificationLanguage.CS
        }
        return NotificationRequest(
            partyId = partyId,
            channel = NotificationChannel.PUSH,
            template = NotificationTemplate.MCP_PAYMENT_DRAFT,
            recipient = partyId.toString(),
            variables = emptyMap(),
            correlationId = proposalId,
            deduplicationKey = UUID.nameUUIDFromBytes("mcp-payment-draft:v1:$proposalId:$partyId".toByteArray(UTF_8)),
            deepLink = MobileDeepLink.mcpPaymentDraft(proposalId),
            language = language,
        )
    }

    private fun JsonNode.canonicalId(field: String): UUID? {
        val value = path(field).stringValueOpt().orElse(null) ?: return null
        return runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value }
    }

    private companion object {
        const val RETRY_ATTEMPTS = 2L
    }
}
