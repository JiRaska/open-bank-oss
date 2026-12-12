// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.sepainstant.infrastructure.kafka

import com.openbank.sepainstant.domain.event.SctInstEvent
import jakarta.enterprise.context.ApplicationScoped
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal

/** The established four-field wire payload, shared by the old producer and durable writer. */
@ApplicationScoped
class SctInstEventPayloadCodec(private val objectMapper: ObjectMapper) {
    companion object {
        private const val NANOS_SCALE = 9
    }

    fun encode(event: SctInstEvent): String = objectMapper.writeValueAsString(
        mapOf(
            "type" to event::class.simpleName,
            "paymentId" to event.paymentId,
            "occurredAt" to BigDecimal.valueOf(event.occurredAt.toEpochSecond())
                .add(BigDecimal.valueOf(event.occurredAt.nano.toLong(), NANOS_SCALE)),
            "sourceService" to event.sourceService,
        ),
    )
}
