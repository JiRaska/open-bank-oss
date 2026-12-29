// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.kafka

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.ErasureReportJson
import com.openbank.libs.messaging.EventRetry
import com.openbank.party.application.usecase.PartyErasureService
import com.openbank.party.domain.model.RejectedErasureReportException
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger

/**
 * Stores what each service did about a `PARTY_ERASED` (#15755). Nothing is acked and dropped: an
 * unreadable report would leave its service looking as if it had never answered, with no trace of why,
 * so it goes to the dead-letter topic like a database failure does. A report that cannot be true goes there
 * too, without a retry.
 */
@ApplicationScoped
class ErasureOutcomeConsumer(private val erasures: PartyErasureService, private val objectMapper: ObjectMapper) {
    private val log = Logger.getLogger(ErasureOutcomeConsumer::class.java)

    @Incoming("erasure-outcomes-in")
    suspend fun consume(payload: String) {
        val report = ErasureReportJson.read(objectMapper, payload)
        EventRetry.withRetry(
            log,
            "erasure outcome of ${report.service}",
            report.partyId,
            isRetryable = { it !is RejectedErasureReportException },
        ) { erasures.record(report) }
    }
}
