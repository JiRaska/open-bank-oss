// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.openbank.libs.messaging.TransientInfrastructureFailure
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import org.eclipse.microprofile.reactive.messaging.Message

/** Shared by both audit consumers: bounds how often one record may be held on a transient failure. */
internal val HOLD_BUDGET = TransientInfrastructureFailure.HoldBudget()

/** The record's broker address; identity of the message object when no Kafka metadata exists. */
internal fun holdKey(message: Message<*>): String {
    val meta = message.getMetadata(IncomingKafkaRecordMetadata::class.java).orElse(null)
        ?: return "local-${System.identityHashCode(message)}"
    return "${meta.topic}/${meta.partition}/${meta.offset}"
}
