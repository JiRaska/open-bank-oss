// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.usecase

import com.fasterxml.jackson.core.io.JsonStringEncoder
import com.openbank.dispute.domain.model.Dispute
import com.openbank.libs.persistence.outbox.OutboxMessage
import java.time.Clock
import java.time.Instant

/**
 * A downstream-facing event describing the compensating action warranted by this dispute's
 * outcome. Deliberately does NOT reference a ledger journal, GL account, or any billing-service
 * concept: this service has no visibility into those. `amount`/`currency` are the compensation
 * amount (full claim for UPHELD, the partial amount for PARTIAL); `accountId`/`transactionId` let
 * a consumer resolve which account/payment to compensate.
 *
 * `disputeType` is what lets a consumer act on one category only. The `refundAttempt`,
 * `refundRevision`, `refundDueDate`, `decidedBy` and `approvedBy` fields are present for an
 * unauthorised payment, whose event is emitted once a second person approved the refund (#15759).
 *
 * `occurredAt` is the resolution instant for every other type, the same as `dispute.resolved` from
 * the same transaction, and the approval instant for an unauthorised payment.
 */
internal fun remediationRequestedOutboxMessage(dispute: Dispute, clock: Clock): OutboxMessage {
    val occurredAt = if (dispute.refund == null) dispute.resolvedAt else dispute.updatedAt
    val refund = dispute.refund?.let {
        """"refundAttempt":${it.attempt},"refundRevision":${it.revision},"refundDueDate":"${it.dueDate}",""" +
            """"decidedBy":${jsonText(it.decidedBy)},"approvedBy":${jsonText(it.approvedBy)},"""
    }.orEmpty()
    return OutboxMessage(
        aggregateId = dispute.id,
        eventType = "dispute.remediation_requested",
        payload = """{"eventType":"dispute.remediation_requested","disputeId":"${dispute.id}",""" +
            """"reference":"${dispute.reference}","accountId":"${dispute.accountId}",""" +
            """"transactionId":"${dispute.transactionId}","partyId":"${dispute.partyId}",""" +
            """"disputeType":"${dispute.disputeType}",""" +
            """"outcome":"${dispute.remediationOutcome}","amount":${dispute.remediationAmount},""" +
            """"currency":"${dispute.currency}",""" +
            refund +
            """"occurredAt":"${occurredAt?.toInstant() ?: Instant.now(clock)}",""" +
            """"sourceService":"${DisputeService.SOURCE_SERVICE}"}""",
        createdAt = Instant.now(clock),
    )
}

/** Tells transaction-service that the refund it could not book was paid outside, and audit what was confirmed. */
internal fun refundPaidManuallyOutboxMessage(dispute: Dispute, clock: Clock): OutboxMessage = OutboxMessage(
    aggregateId = dispute.id,
    eventType = "dispute.refund_paid_manually",
    payload = """{"eventType":"dispute.refund_paid_manually","disputeId":"${dispute.id}",""" +
        """"reference":"${dispute.reference}","partyId":"${dispute.partyId}",""" +
        """"accountId":"${dispute.accountId}","transactionId":"${dispute.transactionId}",""" +
        """"amount":${dispute.remediationAmount},"currency":"${dispute.currency}",""" +
        """"refundRevision":${dispute.refund?.revision},""" +
        """"manualReference":${jsonText(dispute.refund?.manualReference)},""" +
        """"recordedBy":${jsonText(dispute.refund?.manualRecordedBy)},""" +
        """"confirmedBy":${jsonText(dispute.refund?.manualConfirmedBy)},""" +
        """"occurredAt":"${dispute.updatedAt.toInstant()}",""" +
        """"sourceService":"${DisputeService.SOURCE_SERVICE}"}""",
    createdAt = Instant.now(clock),
)

/** A principal name comes from the identity provider, so it is escaped rather than trusted. */
private fun jsonText(value: String?): String = value?.let {
    "\"" + String(JsonStringEncoder.getInstance().quoteAsString(it)) + "\""
} ?: "null"
