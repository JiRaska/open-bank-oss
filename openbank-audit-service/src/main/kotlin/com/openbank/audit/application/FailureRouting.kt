// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.openbank.libs.messaging.TransientInfrastructureFailure
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import org.apache.kafka.common.header.Headers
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

/** Every retry topic this service consumes starts with this (application.yaml, kafka-retry-topics.yaml). */
internal const val RETRY_TOPIC_PREFIX = "openbank.retry."

// Header names written by SmallRye's KafkaDelayedRetryTopic (4.37: DELAYED_RETRY_TOPIC/_PARTITION/_OFFSET).
internal const val DELAYED_RETRY_TOPIC_HEADER = "delayed-retry-topic"
internal const val DELAYED_RETRY_PARTITION_HEADER = "delayed-retry-partition"
internal const val DELAYED_RETRY_OFFSET_HEADER = "delayed-retry-offset"

/** Where a record was FIRST delivered: topic, partition, offset. */
internal data class OriginalCoordinates(val topic: String?, val partition: Int?, val offset: Long?)

/**
 * The coordinates a record had on its FIRST delivery, so that identity (entry id derived from the
 * record address) and topic attribution do not change when the delayed-retry strategy redelivers it
 * from `openbank.retry.audit.<channel>_retry_<ms>` — otherwise a retried record would be stored as
 * a second, differently attributed row.
 *
 * SmallRye writes the CURRENT record's topic/partition/offset into the three `delayed-retry-*`
 * headers (replacing them) and then copies every header the incoming record carried, so after two
 * retries each header occurs more than once and their order is an implementation detail. What is
 * stable: the triples are written together, and exactly one of them names a topic that is not a
 * retry topic — the original. Pick that one. A first delivery (not from a retry topic) keeps its own
 * coordinates; a retry-topic record without a usable header keeps its own too (never invented).
 */
internal fun originalCoordinates(
    topic: String?,
    partition: Int?,
    offset: Long?,
    headers: Headers?,
): OriginalCoordinates {
    val own = OriginalCoordinates(topic, partition, offset)
    if (topic == null || !topic.startsWith(RETRY_TOPIC_PREFIX) || headers == null) return own
    fun values(key: String) = headers.headers(key).map { it.value()?.toString(Charsets.UTF_8) }
    val topics = values(DELAYED_RETRY_TOPIC_HEADER)
    val partitions = values(DELAYED_RETRY_PARTITION_HEADER)
    val offsets = values(DELAYED_RETRY_OFFSET_HEADER)
    val i = topics.indexOfFirst { it != null && it.isNotBlank() && !it.startsWith(RETRY_TOPIC_PREFIX) }
    if (i < 0 || i >= partitions.size || i >= offsets.size) return own
    val p = partitions[i]?.toIntOrNull()
    val o = offsets[i]?.toLongOrNull()
    if (p == null || o == null) return own
    return OriginalCoordinates(topics[i], p, o)
}
