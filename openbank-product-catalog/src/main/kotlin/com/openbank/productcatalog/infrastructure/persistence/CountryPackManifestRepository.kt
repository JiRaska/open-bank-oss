// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackManifest
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

@ApplicationScoped
class CountryPackManifestRepository(private val pool: Pool) {
    suspend fun insert(id: UUID, manifest: CountryPackManifest, maker: UUID) {
        pool.preparedQuery(
            """INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id,
                channel, customer_segment, digest, snapshot, proposed_by)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11)""",
        ).execute(
            Tuple.tuple().addUUID(id).addUUID(manifest.market.bankId).addUUID(manifest.market.establishmentId)
                .addString(manifest.market.hostCountry).addString(manifest.market.mode.name)
                .addUUID(manifest.market.offeringId).addString(manifest.market.channel)
                .addString(manifest.market.customerSegment).addString(manifest.digest())
                .addString(String(CanonicalPackHash.canonicalBytes(manifest), Charsets.UTF_8)).addUUID(maker),
        ).awaitSuspending()
    }

    suspend fun approve(id: UUID, checker: UUID): Boolean = pool
        .preparedQuery("SELECT approve_country_pack_manifest($1, $2)")
        .execute(Tuple.of(id, checker)).awaitSuspending().first().getBoolean(0)

    suspend fun get(id: UUID): CountryPackManifestRow? = pool.preparedQuery(
        "SELECT digest, snapshot, approved_by IS NOT NULL AS approved FROM country_pack_manifests WHERE id = $1",
    ).execute(Tuple.of(id)).awaitSuspending().firstOrNull()?.let {
        CountryPackManifestRow(id, it.getString("digest"), it.getString("snapshot"), it.getBoolean("approved"))
    }
}

data class CountryPackManifestRow(val id: UUID, val digest: String, val snapshot: String, val approved: Boolean)
