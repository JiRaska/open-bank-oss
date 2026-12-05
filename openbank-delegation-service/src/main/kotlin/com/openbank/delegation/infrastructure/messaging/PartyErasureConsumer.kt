// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.messaging

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore
import com.openbank.libs.messaging.EventRetry
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.util.UUID

/**
 * `PARTY_ERASED` from party-service (GDPR Art. 17, ADR-0118) — the fleet erasure event the other
 * party-data holders already consume. Here it deletes the erased party's MCP connection ACTIVITY
 * (#16650) and its last-use stamp. Grants themselves are authority records and are not erased.
 *
 * Failure rule (the #5698 lesson): a malformed or foreign event is unretryable and acked; a failing
 * delete is retried, then RETHROWN so the channel's dead-letter queue parks it — never acked as
 * handled. [McpConnectionActivityStore.eraseParty] is idempotent, so a redelivery is safe.
 *
 * The channel exists only while `openbank.delegation.party-erasure-consumer.enabled` is true, so the
 * KafkaUser ACLs and the DLQ topic can land before the image that consumes.
 */
@ApplicationScoped
class PartyErasureConsumer(
    private val activity: McpConnectionActivityStore,
    private val objectMapper: ObjectMapper,
    private val meters: MeterRegistry,
) {
    private val log = Logger.getLogger(PartyErasureConsumer::class.java)

    init {
        RESULTS.forEach { meters.counter(METRIC, TAG, it) }
    }

    @Incoming(CHANNEL)
    suspend fun consume(payload: String) {
        val node = runCatching { objectMapper.readTree(payload) }.getOrNull()
        if (node == null) {
            // Never the payload: a party event carries personal data.
            log.warnf("[%s] unparseable event (%d chars), acking", CHANNEL, payload.length)
            meters.counter(METRIC, TAG, IGNORED).increment()
            return
        }
        if (node.path("eventType").asText() != PARTY_ERASED) {
            meters.counter(METRIC, TAG, IGNORED).increment()
            return
        }
        val party = runCatching { UUID.fromString(node.path("partyId").asText()) }.getOrNull()
        if (party == null) {
            log.warnf("[%s] PARTY_ERASED without a valid partyId, acking", CHANNEL)
            meters.counter(METRIC, TAG, IGNORED).increment()
            return
        }
        EventRetry.withRetry(log, "MCP connection activity erasure", party) { activity.eraseParty(party) }
        meters.counter(METRIC, TAG, ERASED).increment()
    }

    companion object {
        const val CHANNEL = "party-events-in"
        const val PARTY_ERASED = "PARTY_ERASED"
        private const val METRIC = "openbank.delegation.party.erasure"
        private const val TAG = "result"
        private const val ERASED = "erased"
        private const val IGNORED = "ignored"
        private val RESULTS = listOf(ERASED, IGNORED)
    }
}
