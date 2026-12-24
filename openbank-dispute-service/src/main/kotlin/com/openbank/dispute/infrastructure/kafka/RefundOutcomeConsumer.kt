// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.kafka

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.domain.model.RefundOutcome
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.libs.messaging.EventRetry
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import org.jboss.logging.Logger
import java.util.UUID

/** Records on the dispute what transaction-service did with the refund it was asked for. */
@ApplicationScoped
class RefundOutcomeConsumer(private val refunds: RefundUseCase, private val mapper: ObjectMapper) {
    private val log = Logger.getLogger(RefundOutcomeConsumer::class.java)

    @Incoming("refund-outcome-in")
    @Suppress("TooGenericExceptionCaught")
    suspend fun consume(message: Message<String>) {
        try {
            val outcome = parseRefundOutcome(mapper.readTree(message.payload))
            EventRetry.withRetry(
                log = log,
                what = "refund outcome",
                key = outcome.disputeId,
                isRetryable = { it !is CancellationException },
            ) { refunds.recordOutcome(outcome).awaitSuspending() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Uni.createFrom().completionStage(message.nack(error)).awaitSuspending()
            return
        }
        Uni.createFrom().completionStage(message.ack()).awaitSuspending()
    }
}

internal fun parseRefundOutcome(event: JsonNode): RefundOutcome {
    val status = when (val outcome = event.required("outcome").asText()) {
        "POSTED" -> RefundStatus.POSTED
        "REFUSED" -> RefundStatus.REFUSED
        "MANUAL_DUE" -> RefundStatus.MANUAL_DUE
        else -> throw IllegalArgumentException("Unknown refund outcome $outcome")
    }
    val transactionId = event.path("refundTransactionId").textValue()?.let(UUID::fromString)
    val reason = event.path("reason").textValue()
    require(status != RefundStatus.POSTED || transactionId != null) { "A posted refund must name its transaction" }
    require(status == RefundStatus.POSTED || reason != null) { "A refund that was not booked must say why" }
    val attempt = event.required("refundAttempt")
    require(attempt.isInt) { "A refund outcome must say which request it answers" }
    return RefundOutcome(
        disputeId = UUID.fromString(event.required("disputeId").asText()),
        attempt = attempt.intValue(),
        status = status,
        refundTransactionId = transactionId,
        reason = reason,
    )
}
