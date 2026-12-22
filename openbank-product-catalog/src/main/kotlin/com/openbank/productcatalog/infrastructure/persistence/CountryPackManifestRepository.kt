// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.CountryPackSnapshots
import com.openbank.productcatalog.domain.passport.CountryPackAdmission
import com.openbank.productcatalog.domain.passport.persistedCountryPackInstant
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.ZoneOffset
import java.util.UUID

@ApplicationScoped
class CountryPackManifestRepository(private val pool: Pool, private val admission: CountryPackAdmission) {
    suspend fun insert(id: UUID, manifest: CountryPackManifest, maker: UUID): Boolean {
        admission.verify(manifest)
        val signature = requireNotNull(manifest.signature)
        return pool.preparedQuery(
            """INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id,
            channel, customer_segment, digest, snapshot, proposed_by, effective_from, effective_until,
            signature_key_id, signature_algorithm, signature_value, signing_input_profile, pack_references_verified)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18)
            ON CONFLICT (digest) DO NOTHING""",
        ).execute(
            Tuple.tuple().addUUID(id).addUUID(manifest.market.bankId).addUUID(manifest.market.establishmentId)
                .addString(manifest.market.hostCountry.code).addString(manifest.market.mode.name)
                .addUUID(manifest.market.offeringId).addString(manifest.market.channel)
                .addString(manifest.market.customerSegment).addString(manifest.digest())
                .addString(String(CanonicalPackHash.canonicalBytes(manifest), Charsets.UTF_8)).addUUID(maker)
                // Vert.x encodes timestamptz by truncating to microseconds. Round half-to-even
                // first so the stored window matches PostgreSQL and StoredCountryPackAdmission.
                .addOffsetDateTime(
                    persistedCountryPackInstant(manifest.envelope.effectiveFrom).atOffset(ZoneOffset.UTC),
                )
                .addOffsetDateTime(
                    manifest.envelope.effectiveUntil?.let(::persistedCountryPackInstant)?.atOffset(ZoneOffset.UTC),
                )
                .addString(signature.keyId).addString(signature.algorithm).addString(signature.value)
                .addString(signature.signingInputProfile).addBoolean(true),
        ).awaitSuspending().rowCount() == 1
    }

    /**
     * The checker pins the expected digest. Approval re-reads the actual persisted bytes, reconstructs
     * the typed manifest and only then asks SQL to atomically bind every scope column to the update.
     */
    suspend fun approve(id: UUID, expectedDigest: String, checker: UUID): Boolean {
        val row = pool.preparedQuery(
            "SELECT digest, snapshot FROM country_pack_manifests WHERE id = $1",
        ).execute(Tuple.of(id)).awaitSuspending().firstOrNull() ?: return false
        return runCatching {
            val snapshot = row.getString("snapshot")
            val manifest = CountryPackSnapshots.parse(snapshot)
            val canonical = CanonicalPackHash.canonicalBytes(manifest)
            val storedDigest = row.getString("digest")
            require(String(canonical, Charsets.UTF_8) == snapshot) { "snapshot changed during canonicalization" }
            admission.verify(manifest, expectedDigest)
            require(manifest.digest() == expectedDigest) { "governed envelopeHash does not match checker" }
            require(storedDigest == expectedDigest) { "persisted digest does not match checker" }
            pool.preparedQuery(
                "SELECT approve_country_pack_manifest($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)",
            ).execute(
                Tuple.tuple().addUUID(id).addUUID(checker).addString(expectedDigest)
                    .addUUID(manifest.market.bankId).addUUID(manifest.market.establishmentId)
                    .addString(manifest.market.hostCountry.code).addString(manifest.market.mode.name)
                    .addUUID(manifest.market.offeringId).addString(manifest.market.channel)
                    .addString(manifest.market.customerSegment),
            ).awaitSuspending().first().getBoolean(0)
        }.getOrDefault(false)
    }

    suspend fun get(id: UUID): CountryPackManifestRow? = pool.preparedQuery(
        "SELECT digest, snapshot, approved_by IS NOT NULL AS approved FROM country_pack_manifests WHERE id = $1",
    ).execute(Tuple.of(id)).awaitSuspending().firstOrNull()?.let {
        CountryPackManifestRow(id, it.getString("digest"), it.getString("snapshot"), it.getBoolean("approved"))
    }
}

data class CountryPackManifestRow(val id: UUID, val digest: String, val snapshot: String, val approved: Boolean)
