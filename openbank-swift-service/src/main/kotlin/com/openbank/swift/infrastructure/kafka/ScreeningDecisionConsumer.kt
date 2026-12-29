// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.kafka

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.messaging.EventRetry
import com.openbank.swift.application.usecase.SwiftScreeningCases
import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger

/**
 * Turns the decision on a compliance case into the end of a screening hold (#15724), as the domestic
 * rail does for its holds. Only CLEARED and BLOCKED decide; every other status keeps the message held.
 * Any event of the case, its creation included, shows that the case exists.
 *
 * Only a case that the held-payment intake opened may decide, because aml-service lets two people decide
 * just those. It says so with `origin`; an event without it decides nothing, whatever its key. The key must
 * then name a stored hold ([SwiftScreeningCases]).
 * Unparseable input and a failed write rethrow, and the channel's `failure-strategy` decides what follows.
 */
@ApplicationScoped
class ScreeningDecisionConsumer(private val objectMapper: ObjectMapper, private val cases: SwiftScreeningCases) {
    private val log = Logger.getLogger(ScreeningDecisionConsumer::class.java)

    @Incoming(CHANNEL)
    suspend fun consume(payload: String) {
        val node = objectMapper.readTree(payload)
        val caseKey = node.path("idempotencyKey").asText("")
        val (messageId, _) = ScreeningCase.parseHoldKey(caseKey) ?: return
        val decision = when (node.path("newStatus").asText()) {
            "CLEARED" -> ScreeningDecisionOutcome.CLEARED
            "BLOCKED" -> ScreeningDecisionOutcome.BLOCKED
            else -> null
        }
        if (node.path("origin").asText("") != HOLD_INTAKE_ORIGIN) {
            if (decision != null) {
                log.errorf("The decided case of SWIFT message %s was not opened by the hold intake; ignored", messageId)
            }
            return
        }
        EventRetry.withRetry(
            log = log,
            what = "screening hold case",
            key = messageId,
            isRetryable = EventRetry.RETRY_UNLESS_DETERMINISTIC,
        ) {
            cases.caseExists(caseKey)
            decision?.let { cases.decide(caseKey, it) }
        }
    }

    companion object {
        const val CHANNEL = "screening-decisions-in"
        const val HOLD_INTAKE_ORIGIN = "PAYMENT_HOLD_INTAKE"
    }
}
