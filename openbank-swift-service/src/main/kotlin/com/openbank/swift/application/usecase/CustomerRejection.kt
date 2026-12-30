// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.swift.domain.model.SwiftMessage

/**
 * Why a customer payment ended REJECTED, and whether the customer is told by a notice. This is the
 * one place that decides it. A screening rejection and an operator decision are silent, as on the
 * domestic rail (#8432).
 */
enum class CustomerRejection(val notifiesCustomer: Boolean) {
    ACCOUNT_STANDING(true),
    NO_STANDING_ANSWER(true),
    SCHEME(true),

    /** The scheme format does not allow the content, so the payment was never sent. */
    MESSAGE_NOT_VALID(true),
    SCREENING(false),
    OPERATOR(false),
}

/** Outbox type of a request to notification-service. The publisher routes it to its own topic. */
const val CUSTOMER_NOTICE_EVENT_TYPE = "swift.customer-notice.requested"

/** One text for every rejection: it must not say or hint why (ADR-0371 decision 7). */
internal const val NEUTRAL_NOTICE_REASON = "we could not complete it"

/**
 * The notice for the rejected [message], or null when nobody is to be told: a silent [cause], or a
 * message without a known customer. It is written in the transaction of the rejection. The
 * deduplication key is the message id, so notification-service keeps one notice per payment however
 * often the row is delivered.
 */
internal fun customerRejectionNotice(
    objectMapper: ObjectMapper,
    message: SwiftMessage,
    cause: CustomerRejection,
): OutboxMessage? {
    val partyId = message.customerPartyId?.takeIf { cause.notifiesCustomer } ?: return null
    return OutboxMessage(
        aggregateId = message.id,
        // The value of CUSTOMER_NOTICE_EVENT_TYPE, spelled out for the event-contract gate.
        eventType = "swift.customer-notice.requested",
        payload = objectMapper.writeValueAsString(
            mapOf(
                "partyId" to partyId.toString(),
                "channel" to "PUSH",
                "template" to "TRANSACTION_FAILED",
                // Informational for PUSH: delivery goes by registered device, not by this value.
                "recipient" to partyId.toString(),
                "variables" to templateVariables(message),
                "correlationId" to message.id.toString(),
                "deduplicationKey" to message.id.toString(),
            ),
        ),
    )
}

/** What the TRANSACTION_FAILED template prints. */
private fun templateVariables(message: SwiftMessage): Map<String, String> = mapOf(
    "amount" to message.amount.amount.toPlainString(),
    "currency" to message.currency,
    "reason" to NEUTRAL_NOTICE_REASON,
)
