// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.messaging

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.sepa.application.port.out.CustomerNotificationPort
import io.smallrye.reactive.messaging.kafka.Record
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.future.await
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Emitter
import java.math.BigDecimal
import java.util.UUID

/**
 * Publishes `TRANSACTION_FAILED` to `openbank.notification.requests` and waits for the broker's answer, so
 * that a failed publish fails the activity and is repeated. The payment id is notification-service's
 * deduplication key: a repeated request creates no second notification.
 */
@ApplicationScoped
class KafkaCustomerNotificationPublisher(
    private val objectMapper: ObjectMapper,
    @Channel("notification-requests-out") private val emitter: Emitter<Record<String, String>>,
) : CustomerNotificationPort {

    override suspend fun notifyPaymentFailed(
        paymentId: UUID,
        partyId: UUID,
        amount: BigDecimal,
        currency: String,
        reason: String,
    ) {
        val request = mapOf(
            "partyId" to partyId.toString(),
            "channel" to "PUSH",
            "template" to "TRANSACTION_FAILED",
            // Informational for PUSH: delivery is by registered device token.
            "recipient" to partyId.toString(),
            "variables" to mapOf(
                "amount" to amount.toPlainString(),
                "currency" to currency,
                "reason" to reason,
            ),
            "deduplicationKey" to paymentId.toString(),
        )
        // Keyed by party so a customer's notifications keep their order on one partition.
        emitter.send(Record.of(partyId.toString(), objectMapper.writeValueAsString(request))).await()
    }
}
