// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PassportMode
import com.openbank.productcatalog.domain.passport.CandidateFacts
import com.openbank.productcatalog.domain.passport.PassportGrantState
import com.openbank.productcatalog.domain.passport.PassportGrantView
import com.openbank.productcatalog.domain.passport.RevisionSnapshot
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

data class PassportGrantFilter(
    val hostCountry: String?,
    val mode: PassportMode?,
    val offeringId: UUID?,
    val state: PassportGrantState?,
    val after: UUID?,
    val limit: Int,
    val at: Instant,
)

/**
 * Read-only access to passport grants. Every statement here is a plain SELECT: no permit-issuing
 * function, no lock, no insert. It never reads `passport_grant_subject_evidence`: per-party KYC
 * evidence is not catalogue-reader data. The simulator and the grant list both go through this class only.
 */
@ApplicationScoped
class PassportGrantReadRepository(private val pool: Pool, private val countryPackGuard: CountryPackRuntimeGuard) {
    suspend fun find(id: UUID): PassportGrantView? =
        pool.preparedQuery("SELECT * FROM passport_grants WHERE id = $1").execute(Tuple.of(id))
            .awaitSuspending().firstOrNull()?.toGrant()

    suspend fun list(filter: PassportGrantFilter): List<PassportGrantView> {
        val at = filter.at.atOffset(ZoneOffset.UTC)
        val args = Tuple.tuple()
            .addString(filter.hostCountry)
            .addString(filter.mode?.name)
            .addUUID(filter.offeringId)
            .addString(filter.state?.name)
            .addOffsetDateTime(at)
            .addUUID(filter.after)
            .addInteger(filter.limit)
        return pool.preparedQuery(LIST).execute(args).awaitSuspending().map { it.toGrant() }
    }

    suspend fun revision(id: UUID): RevisionSnapshot? = pool.preparedQuery(
        "SELECT id, offering_id, state, effective_from, effective_to FROM catalog_revisions WHERE id = $1",
    ).execute(Tuple.of(id)).awaitSuspending().firstOrNull()?.let {
        RevisionSnapshot(
            id = it.getUUID("id"),
            offeringId = it.getUUID("offering_id"),
            state = it.getString("state"),
            effectiveFrom = it.getOffsetDateTime("effective_from").toInstant(),
            effectiveTo = it.getOffsetDateTime("effective_to")?.toInstant(),
        )
    }

    /** Every grant on the offering plus the facts admission reads for it. Scope filtering is the domain's. */
    suspend fun candidates(offeringId: UUID, at: Instant): List<CandidateFacts> = pool.withTransaction { connection ->
        connection.preparedQuery(CANDIDATES).execute(Tuple.of(offeringId)).chain { rows ->
            rows.fold(Uni.createFrom().item(mutableListOf<CandidateFacts>())) { result, row ->
                result.chain { candidates ->
                    val market = MarketKey(
                        row.getUUID("bank_id"),
                        row.getUUID("establishment_id"),
                        MarketCountry(row.getString("host_country").trim()),
                        PassportMode.valueOf(row.getString("mode")),
                        row.getUUID("offering_id"),
                        row.getString("channel"),
                        row.getString("customer_segment"),
                    )
                    countryPackGuard.verify(connection, market, row.getString("pack_set_digest"), at).map { verified ->
                        candidates += CandidateFacts(
                            grant = row.toGrant(),
                            offeringMarketCountries = row.getArrayOfStrings("market_countries")?.toSet().orEmpty(),
                            countryPackApproved = verified,
                        )
                        candidates
                    }
                }
            }
        }
    }.awaitSuspending()

    private fun Row.toGrant() = PassportGrantView(
        id = getUUID("id"),
        bankId = getUUID("bank_id"),
        establishmentId = getUUID("establishment_id"),
        hostCountry = getString("host_country").trim(),
        mode = PassportMode.valueOf(getString("mode")),
        offeringId = getUUID("offering_id"),
        channel = getString("channel"),
        customerSegment = getString("customer_segment"),
        packSetDigest = getString("pack_set_digest"),
        evidenceRef = getString("evidence_ref"),
        proposedBy = getUUID("proposed_by"),
        approvedBy = getUUID("approved_by"),
        approvedAt = getOffsetDateTime("approved_at")?.toInstant(),
        approvalReason = getString("approval_reason"),
        effectiveFrom = getOffsetDateTime("effective_from").toInstant(),
        effectiveUntil = getOffsetDateTime("effective_until").toInstant(),
        revokedAt = getOffsetDateTime("revoked_at")?.toInstant(),
        revokedBy = getUUID("revoked_by"),
        revokeReason = getString("revoke_reason"),
    )

    private companion object {
        // The CASE must stay equal to PassportGrantView.stateAt; PassportGrantReadResourceTest checks it.
        val LIST = """
            SELECT * FROM passport_grants g
            WHERE ($1::TEXT IS NULL OR g.host_country::TEXT = $1)
                AND ($2::TEXT IS NULL OR g.mode = $2)
                AND ($3::UUID IS NULL OR g.offering_id = $3)
                AND ($4::TEXT IS NULL OR $4 = CASE
                    WHEN g.revoked_at IS NOT NULL AND g.revoked_at <= $5 THEN 'REVOKED'
                    WHEN g.effective_until <= $5 THEN 'EXPIRED'
                    WHEN g.approved_at IS NOT NULL AND g.approved_at <= $5 THEN 'APPROVED'
                    ELSE 'PROPOSED' END)
                AND ($6::UUID IS NULL OR g.id > $6)
            ORDER BY g.id
            LIMIT $7
        """.trimIndent()
        val CANDIDATES = """
            SELECT g.*,
                ARRAY(SELECT jsonb_array_elements_text(
                    CASE WHEN jsonb_typeof(o.market -> 'countries') = 'array' THEN o.market -> 'countries'
                         ELSE '[]'::JSONB END)) AS market_countries
            FROM passport_grants g JOIN catalog_offerings o ON o.id = g.offering_id
            WHERE g.offering_id = $1
        """.trimIndent()
    }
}
