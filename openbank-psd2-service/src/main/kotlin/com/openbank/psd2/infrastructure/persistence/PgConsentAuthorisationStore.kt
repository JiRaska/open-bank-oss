// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import com.openbank.psd2.application.port.out.ConsentAuthorisationStore
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

@ApplicationScoped
class PgConsentAuthorisationStore(private val pool: PgPool) : ConsentAuthorisationStore {

    override suspend fun add(consentId: String, challengeId: UUID) {
        pool.preparedQuery(
            "INSERT INTO consent_authorisation (challenge_id, consent_id) VALUES ($1, $2) ON CONFLICT DO NOTHING",
        ).execute(Tuple.of(challengeId, UUID.fromString(consentId))).awaitSuspending()
    }

    override suspend fun of(consentId: String): List<UUID> = pool.preparedQuery(
        "SELECT challenge_id FROM consent_authorisation WHERE consent_id = $1 ORDER BY created_at DESC LIMIT 5",
    ).execute(Tuple.of(UUID.fromString(consentId))).awaitSuspending().map { it.getUUID("challenge_id") }
}
