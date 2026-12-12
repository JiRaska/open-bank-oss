// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.eclipse.microprofile.reactive.messaging.Message
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Sends one stripped snapshot to openbank.restriction.snapshots (compacted, keyed by restrictionId so
 * every revision of one restriction lands on one partition in order) and blocks until the broker
 * acknowledges it. Only [RestrictionOutboxRelay] calls this, outside any JDBC transaction.
 */
@ApplicationScoped
class RestrictionSnapshotPublisher(
    @Channel("restriction-snapshots-out") private val emitter: Emitter<String>,
) {
    fun publish(restrictionId: UUID, payload: String, timeoutSeconds: Long) {
        val ack = CompletableFuture<Void?>()
        val message = Message.of(payload)
            .addMetadata(OutgoingKafkaRecordMetadata.builder<String>().withKey(restrictionId.toString()).build())
            .withAck {
                ack.complete(null)
                CompletableFuture.completedFuture(null)
            }
            .withNack { failure ->
                ack.completeExceptionally(failure)
                CompletableFuture.completedFuture(null)
            }
        emitter.send(message)
        ack.get(timeoutSeconds, TimeUnit.SECONDS)
    }
}
