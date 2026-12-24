// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.kafka

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.messaging.EventRetry
import com.openbank.transaction.application.usecase.DisputeRefundService
import com.openbank.transaction.domain.model.DisputeRefundRequest
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import org.jboss.logging.Logger
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletionStage

/**
 * Stores refund requests for unauthorised payments. It books nothing itself: an acknowledged record
 * is one whose request is committed, and the refund schedule takes it from there.
 */
@ApplicationScoped
class DisputeRefundConsumer(private val refunds: DisputeRefundService, mapper: ObjectMapper) {
    private val exactAmounts = mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val log = Logger.getLogger(DisputeRefundConsumer::class.java)

    @Incoming("dispute-refund-requests-in")
    @Suppress("TooGenericExceptionCaught")
    suspend fun consume(message: Message<String>) {
        try {
            val event = exactAmounts.readTree(message.payload)
            val manual = parseManualRefund(event)
            val request = if (manual == null) parseDisputeRefundRequest(event) else null
            val disputeId = manual ?: request?.disputeId
            if (disputeId != null) {
                EventRetry.withRetry(
                    log = log,
                    what = "dispute refund event",
                    key = disputeId,
                    // A second request with other facts will not change by waiting.
                    isRetryable = { it !is CancellationException && it !is IllegalStateException },
                ) { if (request != null) refunds.receive(request) else refunds.recordManualPayment(disputeId) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            message.nack(error).await()
            return
        }
        message.ack().await()
    }
}

/**
 * Null for every event that is not a refund request for an unauthorised payment. An event without
 * `disputeType` predates the field, so its category is unknown and it is never paid.
 */
internal fun parseDisputeRefundRequest(event: JsonNode): DisputeRefundRequest? {
    if (event.path("eventType").asText() != "dispute.remediation_requested") return null
    if (event.path("disputeType").asText() != "UNAUTHORIZED") return null
    val amount = event.path("amount")
    require(amount.isNumber && amount.decimalValue().scale() <= MAX_AMOUNT_SCALE) {
        "Refund request has no usable amount"
    }
    val attempt = event.required("refundAttempt")
    require(attempt.isInt && attempt.intValue() > 0) { "Refund request has no usable attempt" }
    return DisputeRefundRequest(
        disputeId = event.uuid("disputeId"),
        originalTransactionId = event.uuid("transactionId"),
        accountId = event.uuid("accountId"),
        fullRefund = when (val outcome = event.required("outcome").asText()) {
            "UPHELD" -> true
            "PARTIAL" -> false
            else -> throw IllegalArgumentException("Refund request has outcome $outcome")
        },
        amount = amount.decimalValue(),
        currencyCode = event.required("currency").asText(),
        dueDate = LocalDate.parse(event.required("refundDueDate").asText()),
        makerId = event.path("decidedBy").textValue(),
        checkerId = event.path("approvedBy").textValue(),
        attempt = attempt.intValue(),
    )
}

/** The dispute whose refund a person paid outside, or null for any other event. */
internal fun parseManualRefund(event: JsonNode): UUID? =
    if (event.path("eventType").asText() == "dispute.refund_paid_manually") event.uuid("disputeId") else null

/** Scale of `dispute_refunds.amount`: a finer amount would be stored as a different one. */
private const val MAX_AMOUNT_SCALE = 6

private fun JsonNode.uuid(field: String): UUID = UUID.fromString(required(field).asText())

private suspend fun <T> CompletionStage<T>.await(): T = Uni.createFrom().completionStage(this).awaitSuspending()
