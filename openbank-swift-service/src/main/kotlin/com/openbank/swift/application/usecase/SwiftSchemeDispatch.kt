// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.swift.application.port.out.SchemeGatewayPort
import com.openbank.swift.application.port.out.SchemeGatewayUnavailableException
import com.openbank.swift.application.port.out.SchemeMessageCheckFailedException
import com.openbank.swift.application.port.out.SchemeMessageInvalidException
import com.openbank.swift.application.port.out.SchemeSubmissionOutcome
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Claims an MT103 before the scheme call (#19437). A message that may already have been sent
 * stays VALIDATED. The claim is cleared only when the gateway proves the request never left, and the
 * message is then checked and submitted again within the bounded retry (#15724).
 *
 * The debtor standing check (#15724) is the last thing before the claim. A message that already
 * carries a claim is returned before that check, so it can never be rejected by it.
 */
@ApplicationScoped
class SwiftSchemeDispatch(
    private val repo: SwiftRepository,
    private val schemeGatewayPort: SchemeGatewayPort,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    private val standing: SwiftDebtorStanding,
) {
    private val log = Logger.getLogger(SwiftSchemeDispatch::class.java)

    @Suppress("TooGenericExceptionCaught")
    suspend fun dispatch(message: SwiftMessage): SwiftMessage {
        if (message.schemeDispatchedAt != null) {
            log.warnf("SWIFT message %s may already have been sent; holding in VALIDATED", message.id)
            return message
        }
        standing.stop(message)?.let { return it }
        // Postgres stores microseconds. The booking write compares the in-memory claim with the
        // reloaded row, so the claim timestamp must already be at that precision.
        val claimedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        if (!repo.claimSchemeDispatch(message.id, claimedAt)) {
            return repo.findById(message.id) ?: message
        }
        val outcome = try {
            schemeGatewayPort.submit(message)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: SchemeMessageInvalidException) {
            log.errorf(ex, "SWIFT message %s cannot be built for the scheme; rejecting it unsent", message.id)
            val rejected = message.copy(
                status = SwiftStatus.REJECTED,
                rejectionReason = INVALID_MESSAGE_REASON,
                updatedAt = Instant.now(clock),
                schemeDispatchedAt = claimedAt,
            )
            return repo.saveWithOutbox(
                rejected,
                swiftStatusChangedEvent(objectMapper, rejected),
                customerRejectionNotice(objectMapper, rejected, CustomerRejection.MESSAGE_NOT_VALID),
            )
        } catch (ex: SchemeMessageCheckFailedException) {
            // observed-by: openbank_swift_debtor_standing_total{outcome="message-check-failed"}
            log.errorf(ex, "SWIFT message %s could not be checked and was not sent; will retry", message.id)
            standing.restart(message.id)
            return repo.findById(message.id) ?: message
        } catch (ex: SchemeGatewayUnavailableException) {
            if (!ex.requestLeftThisProcess) standing.reopen(message.id)
            log.warnf(ex, "SWIFT message %s held after scheme submission failure", message.id)
            return repo.findById(message.id) ?: message
        } catch (ex: Exception) {
            log.warnf(ex, "SWIFT message %s held after an unexpected scheme submission error", message.id)
            return repo.findById(message.id) ?: message
        }
        return applyVerdict(message, claimedAt, outcome)
    }

    /** The scheme answered. A failed write leaves the claim in place. */
    private suspend fun applyVerdict(
        message: SwiftMessage,
        claimedAt: Instant,
        outcome: SchemeSubmissionOutcome,
    ): SwiftMessage {
        val now = Instant.now(clock)
        val updated = message.copy(
            status = if (outcome.accepted) SwiftStatus.SENT else SwiftStatus.REJECTED,
            rawMt = outcome.rawMt,
            rejectionReason = rejectionOf(outcome.accepted, outcome.reasonCode),
            updatedAt = now,
            schemeDispatchedAt = claimedAt,
        )
        val event = swiftStatusChangedEvent(objectMapper, updated)
        return if (outcome.accepted) {
            repo.acceptForBooking(updated, event)
        } else {
            repo.saveWithOutbox(
                updated,
                event,
                customerRejectionNotice(objectMapper, updated, CustomerRejection.SCHEME),
            )
        }
    }

    /** When the sweep may take over a message whose release started at [now] and did not finish. */
    fun leaseUntil(now: Instant): Instant = standing.leaseUntil(now)

    private fun rejectionOf(accepted: Boolean, reasonCode: String?): String? =
        if (accepted) null else "scheme reject (pacs.002): ${reasonCode ?: "unspecified"}"

    companion object {
        /** [SwiftMessage.rejectionReason] of a message whose content the scheme format does not allow. */
        const val INVALID_MESSAGE_REASON = "MESSAGE_NOT_VALID"
    }
}

/** The one `swift.message.status-changed` envelope. The event-contract gate reads the literal here. */
internal fun swiftStatusChangedEvent(objectMapper: ObjectMapper, message: SwiftMessage) = OutboxMessage(
    aggregateId = message.id,
    eventType = "swift.message.status-changed",
    payload = objectMapper.writeValueAsString(
        mapOf(
            "sourceService" to SwiftService.SOURCE_SERVICE,
            "swiftMessageId" to message.id.toString(),
            "paymentSagaRef" to message.transactionReference,
            "status" to message.status.name,
            "messageType" to message.messageType.name,
            "amount" to message.amount.amount,
            "currency" to message.currency,
            "occurredAt" to message.updatedAt.toString(),
        ),
    ),
)
