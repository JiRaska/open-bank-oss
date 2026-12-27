// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.kafka

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureHandler
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.MutinyEmitter
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Incoming
import java.time.Clock

/** In-memory delivery for PostgreSQL retention tests. The packaged service does not subscribe. */
@ApplicationScoped
class PartyErasureFixture(
    private val erasure: PartyDataErasure,
    mapper: ObjectMapper,
    @Channel("erasure-outcomes-out") private val outcomes: MutinyEmitter<String>,
) {
    private val handler = PartyErasureHandler("openbank-document-service", mapper, Clock.systemUTC())

    @Incoming("party-events-in")
    suspend fun consume(payload: String) {
        handler.handle(payload, { erasure.erase(it.partyId) }, { outcomes.send(it).awaitSuspending() })
    }
}
