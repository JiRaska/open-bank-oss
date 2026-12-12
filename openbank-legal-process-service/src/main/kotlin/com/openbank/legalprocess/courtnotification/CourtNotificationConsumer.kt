// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.synthetic.SyntheticTaint
import io.smallrye.reactive.messaging.annotations.Blocking
import jakarta.enterprise.context.ApplicationScoped
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.nio.charset.StandardCharsets

/**
 * Turns account-service's protected-account events into court-notification obligations (o.s.ř.
 * §304c(1), #18099). Reads `openbank.accounts.account.created` (the account outbox topic) as the
 * consumer group `openbank-legal-process-service` and ignores every other event type on it.
 *
 * Blocking on purpose: the service is JDBC (Agroal) only. Delivery is at-least-once; [record] is
 * idempotent on the event id and on (request, kind). A record that is ours but unreadable, or a
 * write that fails, is THROWN: the channel's `failure-strategy: dead-letter-queue` parks it on
 * `openbank.dlq.legal-process.court-notification-events-in` for replay — never acked and lost.
 * Logs carry the event id and counts only, never the payload.
 */
@ApplicationScoped
internal class CourtNotificationConsumer(
    private val store: PostgresCourtNotifications,
    private val metrics: CourtNotificationMetrics,
    private val objectMapper: ObjectMapper,
    @ConfigProperty(name = "legal.court-notification.established-days", defaultValue = "7")
    private val establishedDays: Long,
) {
    private val log = Logger.getLogger(CourtNotificationConsumer::class.java)

    @Incoming("court-notification-events-in")
    @Blocking
    fun consume(record: ConsumerRecord<String, String>) {
        val type = header(record, OutboxKafkaHeaders.HEADER_EVENT_TYPE)
        if (type !in CourtNotificationEvents.TYPES) return
        val trigger = try {
            val payload = objectMapper.readTree(record.value() ?: throw MalformedCourtNotificationEvent())
            CourtNotificationEvents.decode(
                type,
                header(record, OutboxKafkaHeaders.HEADER_EVENT_ID),
                payload,
                establishedDays,
            )
        } catch (_: JacksonException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: run {
            metrics.consumed("malformed")
            throw MalformedCourtNotificationEvent()
        }
        val synthetic = SyntheticTaint.isTainted(header(record, OutboxKafkaHeaders.HEADER_SYNTHETIC))
        val recorded = store.record(trigger, synthetic)
        when {
            recorded.duplicate -> metrics.consumed("duplicate")
            synthetic -> metrics.consumed("synthetic")
            recorded.courts == 0 -> {
                // The duty exists but no verified, attested court notice names this debtor: legal
                // must find the courts by hand. Counted and alerted (LegalCourtNotificationUnmatched).
                metrics.consumed("unmatched")
                log.warnf("court notification event %s matched no verified court notice", trigger.eventId)
            }
            else -> metrics.consumed("recorded")
        }
    }

    private fun header(record: ConsumerRecord<String, String>, name: String): String? =
        record.headers().lastHeader(name)?.value()?.toString(StandardCharsets.UTF_8)
}
