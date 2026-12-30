// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.messaging

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureHandler
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.MutinyEmitter
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Incoming
import java.time.Clock

/**
 * `PARTY_ERASED` (GDPR Art. 17, ADR-0118). The answer goes to party-service, which alerts when it is missing.
 * A failure is retried and then nacked; the configured `failure-strategy` decides what follows.
 */
@ApplicationScoped
class PartyErasureConsumer(
    private val erasure: PartyDataErasure,
    mapper: ObjectMapper,
    @Channel("erasure-outcomes-out") private val outcomes: MutinyEmitter<String>,
) {
    private val handler = PartyErasureHandler("openbank-lending-service", mapper, Clock.systemUTC())

    @Incoming("party-events-in")
    suspend fun consume(payload: String) {
        handler.handle(payload, { erasure.erase(it.partyId) }, { outcomes.send(it).awaitSuspending() })
    }
}
