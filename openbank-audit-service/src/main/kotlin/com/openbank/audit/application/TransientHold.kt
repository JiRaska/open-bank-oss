// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.openbank.libs.messaging.TransientInfrastructureFailure
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import org.eclipse.microprofile.reactive.messaging.Message
import java.time.Duration
import java.time.Instant

/** Config key both audit consumers read for the hold bound (ISO-8601 duration). */
internal const val TRANSIENT_HOLD_MAX_AGE_KEY = "openbank.audit.transient-hold-max-age"
internal const val TRANSIENT_HOLD_MAX_AGE_DEFAULT = "PT30M"

/**
 * True ⇒ leave this record UN-ACKED (no ack, no nack) for redelivery instead of dead-lettering it.
 *
 * Recovery path: the throttled commit strategy cannot commit past the un-acked offset; after
 * `throttled.unprocessed-record-max-age.ms` the channel reports unhealthy on `/q/health/live`
 * (SmallRye Kafka health is on by default and this service does not disable it), the pod is
 * restarted — or on shutdown the partition simply moves — and the next owner redelivers from the
 * last committed offset. Everything after the held record is replayed too, which is safe because
 * [com.openbank.audit.infrastructure.persistence.AuditRepository.save] de-duplicates by entry id.
 * Bounded by the record's Kafka timestamp (see [TransientInfrastructureFailure.shouldHold]); a
 * message with no Kafka metadata is never held.
 */
internal fun shouldHoldForRedelivery(
    message: Message<*>,
    failure: Throwable,
    maxHoldAge: Duration,
    now: Instant = Instant.now(),
): Boolean {
    val meta = message.getMetadata(IncomingKafkaRecordMetadata::class.java).orElse(null)
    return TransientInfrastructureFailure.shouldHold(failure, meta?.timestamp, now, maxHoldAge)
}
