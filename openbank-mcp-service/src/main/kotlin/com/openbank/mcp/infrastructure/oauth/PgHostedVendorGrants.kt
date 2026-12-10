// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.oauth

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Scope
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import java.time.ZoneOffset
import java.util.UUID

internal class PgHostedVendorGrants(private val pool: PgPool) {
    class Identity(
        val vendor: Vendor,
        val connectionId: UUID,
        val clientId: String = vendor.clientId,
        val scope: Scope = Scope.BALANCE,
    ) {
        val scopedClientId: String? get() = clientId.takeUnless { it == vendor.clientId }
    }

    suspend fun create(
        identity: Identity,
        accessDigest: String,
        refreshDigest: String,
        deadline: HostedConsentDeadline?,
    ): Boolean = pool.preparedQuery(
        """
        WITH family AS (
            INSERT INTO mcp_hosted_vendor_families
                (family_id, connection_id, vendor, expires_at, scoped_client_id, approved_scope, consent_expires_at)
            SELECT $1, $2, $3, CASE WHEN $9 THEN LEAST($8, statement_timestamp() + interval '720 hours')
                    ELSE COALESCE($8, statement_timestamp() + interval '30 days') END, $6, $7, $8
            WHERE $8 IS NULL OR $8 > statement_timestamp()
            RETURNING family_id, generation, expires_at
        )
        INSERT INTO mcp_hosted_vendor_tokens (token_digest, kind, family_id, generation, expires_at)
        SELECT $4, 'ACCESS', family_id, generation, LEAST(expires_at, statement_timestamp() + interval '5 minutes')
        FROM family
        UNION ALL
        SELECT $5, 'REFRESH', family_id, generation, expires_at FROM family
        """.trimIndent(),
    ).execute(
        Tuple.of(
            Ids.newId(),
            identity.connectionId,
            identity.vendor.name,
            accessDigest,
            refreshDigest,
            identity.scopedClientId,
        ).addString(identity.scope.wire)
            .addValue(deadline?.expiresAt?.atOffset(ZoneOffset.UTC))
            .addBoolean(deadline?.idleLimited == true),
    ).awaitSuspending().rowCount() == 2

    suspend fun accessIdentity(digest: String): Identity? = pool.preparedQuery(
        """
        SELECT f.vendor, f.connection_id, f.scoped_client_id, f.approved_scope
        FROM mcp_hosted_vendor_tokens t
        JOIN mcp_hosted_vendor_families f ON f.family_id = t.family_id
        WHERE t.kind = 'ACCESS' AND t.token_digest = $1 AND f.revoked_at IS NULL
            AND f.expires_at > statement_timestamp() AND t.expires_at > statement_timestamp()
        """.trimIndent(),
    ).execute(Tuple.of(digest)).awaitSuspending().firstOrNull()?.let {
        val vendor = Vendor.valueOf(it.getString("vendor"))
        val scope = Scope.stored(it.getString("approved_scope")) ?: return@let null
        Identity(vendor, it.getUUID("connection_id"), it.getString("scoped_client_id") ?: vendor.clientId, scope)
    }

    /** A used generation revokes its family before we consult any remote grant authority. */
    suspend fun refreshIdentity(digest: String, vendor: Vendor, clientId: String): Identity? = pool.preparedQuery(
        """
        WITH candidate AS (
            SELECT f.family_id, f.connection_id, f.generation, t.generation AS presented, t.expires_at, f.approved_scope
            FROM mcp_hosted_vendor_tokens t
            JOIN mcp_hosted_vendor_families f ON f.family_id = t.family_id
            WHERE t.kind = 'REFRESH' AND t.token_digest = $1 AND f.vendor = $2
                AND f.scoped_client_id IS NOT DISTINCT FROM $3
                AND f.revoked_at IS NULL AND f.expires_at > statement_timestamp()
            FOR UPDATE OF f
        ), revoked AS (
            UPDATE mcp_hosted_vendor_families f
            SET revoked_at = statement_timestamp()
            FROM candidate c
            WHERE f.family_id = c.family_id AND c.presented <> c.generation
        )
        SELECT connection_id, approved_scope FROM candidate
        WHERE presented = generation AND expires_at > statement_timestamp()
        """.trimIndent(),
    ).execute(
        Tuple.of(
            digest,
            vendor.name,
            clientId.takeUnless {
                it == vendor.clientId
            },
        ),
    ).awaitSuspending().firstOrNull()?.let {
        val scope = Scope.stored(it.getString("approved_scope")) ?: return@let null
        Identity(vendor, it.getUUID("connection_id"), clientId, scope)
    }

    /**
     * The lock serializes refreshes. An expiry earlier than the signed consent deadline is the
     * rolling inactivity deadline. Once it reaches the absolute deadline it stays there, as do
     * older fixed-deadline read grants. Online grants have no absolute deadline.
     */
    suspend fun rotate(
        refreshDigest: String,
        identity: Identity,
        nextAccessDigest: String,
        nextRefreshDigest: String,
    ): Boolean = pool.preparedQuery(
        """
        WITH candidate AS (
            SELECT f.family_id, f.generation, t.generation AS presented
            FROM mcp_hosted_vendor_tokens t
            JOIN mcp_hosted_vendor_families f ON f.family_id = t.family_id
            WHERE t.token_digest = $1 AND t.kind = 'REFRESH'
                AND f.vendor = $2 AND f.connection_id = $3 AND f.revoked_at IS NULL
                AND f.scoped_client_id IS NOT DISTINCT FROM $6 AND f.approved_scope = $7
                AND f.expires_at > statement_timestamp()
                AND (t.generation <> f.generation OR t.expires_at > statement_timestamp())
            FOR UPDATE OF f
        ), rotated AS (
            UPDATE mcp_hosted_vendor_families f
            SET generation = f.generation + 1,
                expires_at = CASE WHEN f.expires_at < f.consent_expires_at
                    THEN LEAST(f.consent_expires_at, statement_timestamp() + interval '720 hours')
                    ELSE COALESCE(f.consent_expires_at, statement_timestamp() + interval '30 days') END
            FROM candidate c
            WHERE f.family_id = c.family_id AND c.presented = c.generation
            RETURNING f.family_id, f.generation, f.expires_at
        ), revoked AS (
            UPDATE mcp_hosted_vendor_families f
            SET revoked_at = statement_timestamp()
            FROM candidate c
            WHERE f.family_id = c.family_id AND c.presented <> c.generation
        )
        INSERT INTO mcp_hosted_vendor_tokens (token_digest, kind, family_id, generation, expires_at)
        SELECT $4, 'ACCESS', family_id, generation, LEAST(expires_at, statement_timestamp() + interval '5 minutes')
        FROM rotated
        UNION ALL
        SELECT $5, 'REFRESH', family_id, generation, expires_at FROM rotated
        """.trimIndent(),
    ).execute(
        Tuple.of(
            refreshDigest,
            identity.vendor.name,
            identity.connectionId,
            nextAccessDigest,
            nextRefreshDigest,
            identity.scopedClientId,
        ).addString(identity.scope.wire),
    ).awaitSuspending().rowCount() == 2

    suspend fun revoke(identity: Identity): Int = pool.preparedQuery(
        """
        UPDATE mcp_hosted_vendor_families
        SET revoked_at = statement_timestamp()
        WHERE connection_id = $1 AND vendor = $2 AND revoked_at IS NULL
        """.trimIndent(),
    ).execute(Tuple.of(identity.connectionId, identity.vendor.name)).awaitSuspending().rowCount()

    /** Used refresh digests remain as tombstones until the family ends. */
    suspend fun deleteExpiredBatch(): Int {
        val expiredAccess = pool.query(
            """
            WITH expired AS (
                SELECT token_digest FROM mcp_hosted_vendor_tokens
                WHERE kind = 'ACCESS' AND expires_at <= statement_timestamp()
                ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED
            )
            DELETE FROM mcp_hosted_vendor_tokens t USING expired
            WHERE t.token_digest = expired.token_digest
            """.trimIndent(),
        ).execute().awaitSuspending().rowCount()
        val expiredFamilies = pool.query(
            """
            WITH expired AS (
                SELECT family_id FROM mcp_hosted_vendor_families
                WHERE expires_at <= statement_timestamp() OR revoked_at IS NOT NULL
                ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED
            )
            DELETE FROM mcp_hosted_vendor_families f USING expired
            WHERE f.family_id = expired.family_id
            """.trimIndent(),
        ).execute().awaitSuspending().rowCount()
        return expiredAccess + expiredFamilies
    }
}
