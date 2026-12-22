// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PassportMode
import com.openbank.productcatalog.domain.passport.CountryPackAdmission
import com.openbank.productcatalog.domain.passport.StoredCountryPack
import com.openbank.productcatalog.domain.passport.StoredCountryPackAdmission
import io.smallrye.mutiny.Uni
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

/**
 * Binds cryptographic verification to the same connection and transaction as the SQL admission.
 * V30 requires this transaction-local, digest-scoped capability in every grant/permit/consume path.
 */
@ApplicationScoped
class CountryPackRuntimeGuard(admission: CountryPackAdmission) {
    private val persisted = StoredCountryPackAdmission(admission)

    fun verifyGrant(connection: SqlConnection, grantId: UUID, approval: Boolean = false): Uni<Boolean> {
        return connection.preparedQuery(
            """
            SELECT bank_id, establishment_id, host_country, mode, offering_id, channel, customer_segment,
                pack_set_digest, CASE WHEN $2 THEN GREATEST(clock_timestamp(), effective_from)
                ELSE clock_timestamp() END AS admission_at
            FROM passport_grants WHERE id = $1
            """.trimIndent(),
        ).execute(Tuple.of(grantId, approval)).chain { rows ->
            val grant = rows.firstOrNull() ?: return@chain Uni.createFrom().item(false)
            val market = MarketKey(
                grant.getUUID("bank_id"),
                grant.getUUID("establishment_id"),
                MarketCountry(grant.getString("host_country").trim()),
                PassportMode.valueOf(grant.getString("mode")),
                grant.getUUID("offering_id"),
                grant.getString("channel"),
                grant.getString("customer_segment"),
            )
            verify(
                connection,
                market,
                grant.getString("pack_set_digest"),
                grant.getOffsetDateTime("admission_at").toInstant(),
            )
        }
    }

    fun verify(connection: SqlConnection, market: MarketKey, digest: String, at: Instant): Uni<Boolean> =
        connection.preparedQuery(EVIDENCE).execute(Tuple.of(digest)).chain { rows ->
            val row = rows.firstOrNull()
            if (row == null || !persisted.verify(row.toStoredCountryPack(), market, digest, at)) {
                Uni.createFrom().item(false)
            } else {
                connection.preparedQuery("SELECT set_config('$VERIFIED_SETTING', $1, true)")
                    .execute(Tuple.of(digest)).map { true }
            }
        }

    private fun Row.toStoredCountryPack() = StoredCountryPack(
        market = MarketKey(
            getUUID("bank_id"),
            getUUID("establishment_id"),
            MarketCountry(getString("host_country").trim()),
            PassportMode.valueOf(getString("mode")),
            getUUID("offering_id"),
            getString("channel"),
            getString("customer_segment"),
        ),
        digest = getString("digest"),
        snapshot = getString("snapshot"),
        proposedBy = getUUID("proposed_by"),
        approvedBy = getUUID("approved_by"),
        approvedSnapshotHash = getString("approved_snapshot_hash"),
        effectiveFrom = getOffsetDateTime("effective_from").toInstant(),
        effectiveUntil = getOffsetDateTime("effective_until")?.toInstant(),
        signatureKeyId = getString("signature_key_id"),
        signatureAlgorithm = getString("signature_algorithm"),
        signatureValue = getString("signature_value"),
        signingInputProfile = getString("signing_input_profile"),
        packReferencesVerified = getBoolean("pack_references_verified"),
    )

    internal companion object {
        const val VERIFIED_SETTING = "openbank.catalog.verified_country_pack"
        val EVIDENCE = """
            SELECT bank_id, establishment_id, host_country, mode, offering_id, channel, customer_segment,
                digest, snapshot, proposed_by, approved_by, approved_snapshot_hash, effective_from, effective_until,
                signature_key_id, signature_algorithm, signature_value, signing_input_profile, pack_references_verified
            FROM country_pack_manifests WHERE digest = $1
        """.trimIndent()
    }
}
