// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.openbank.libs.messaging.TransientInfrastructureFailure
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import org.eclipse.microprofile.reactive.messaging.Message
import org.eclipse.microprofile.reactive.messaging.Metadata

/** Must equal `dead-letter-queue.topic` of each channel in application.yaml (pinned by a test). */
internal const val AGENT_AUDIT_DLQ_TOPIC = "openbank.dlq.audit.agent-audit-events-in"
internal const val AUDIT_DLQ_TOPIC = "openbank.dlq.audit.audit-events-in"

/**
 * NACK a failed record so the channel's `delayed-retry-topic` failure strategy routes it correctly.
 *
 * - TRANSIENT infrastructure failure (closed pool at shutdown, database restarting — decided by
 *   exception type and SQLSTATE only, see [TransientInfrastructureFailure]): plain NACK. The
 *   strategy re-publishes the record to the next retry topic (10 s, 60 s, 600 s …) and acks the
 *   original, so the source partition keeps moving and no pod restart is involved. When
 *   `delayed-retry-topic.max-retries` or `.timeout` (measured from the record's first processing)
 *   is exceeded, the strategy sends it to the DLQ.
 * - Anything else is POISON: NACK with an [OutgoingKafkaRecordMetadata] naming the DLQ topic. The
 *   strategy honours that topic override, so a record that can never succeed goes straight to the
 *   DLQ instead of burning hours of retries.
 */
internal suspend fun nackRouted(message: Message<*>, failure: Throwable, dlqTopic: String) {
    val metadata = if (TransientInfrastructureFailure.isTransient(failure)) {
        Metadata.empty()
    } else {
        Metadata.of(OutgoingKafkaRecordMetadata.builder<Any>().withTopic(dlqTopic).build())
    }
    Uni.createFrom().completionStage(message.nack(failure, metadata)).awaitSuspending()
}
