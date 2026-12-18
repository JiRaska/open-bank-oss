// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.contract

import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** Selects account's and balance's elevation interactions; court-notice states never contain this text. */
const val ELEVATION_STATE = "admin elevation"

/** Puts the one contract elevation into the state an interaction names; the append-only log is never touched. */
class ElevationPactState(private val dataSource: DataSource) {
    fun live() = grant(expiresAt = Instant.now().plus(Duration.ofMinutes(30)))

    fun expired() = grant(expiresAt = Instant.now().minus(Duration.ofMinutes(30)))

    private fun grant(expiresAt: Instant) = dataSource.connection.use { db ->
        db.prepareStatement(
            """
            INSERT INTO legal_admin_elevation
              (elevation_id, subject, roles, access, reason, ticket_ref, status, granted_at, expires_at)
            VALUES (?, 'pact-elevated-admin', ARRAY['ROLE_LEGAL_APPROVER'], 'WRITE',
              'Contract replay of an admin elevation', '#18908', 'ACTIVE', ?, ?)
            ON CONFLICT (elevation_id) DO UPDATE SET status = 'ACTIVE', ended_at = NULL,
              granted_at = EXCLUDED.granted_at, expires_at = EXCLUDED.expires_at
            """.trimIndent(),
        ).use { sql ->
            sql.setObject(1, UUID.fromString("e1e1e1e1-0000-4000-8000-000000000001"))
            sql.setTimestamp(2, Timestamp.from(expiresAt.minus(Duration.ofHours(1))))
            sql.setTimestamp(3, Timestamp.from(expiresAt))
            check(sql.executeUpdate() == 1)
        }
    }
}

/** The verified machine identity of the Keycloak client [client], as the replayed consumer would present it. */
fun pactCallerIdentity(client: String): QuarkusSecurityIdentity {
    val name = "service-account-$client"
    val jwt = object : JsonWebToken {
        private val claims = mapOf(
            "azp" to client,
            "client_id" to client,
            "preferred_username" to name,
            "sub" to name,
        )

        override fun getName(): String = name
        override fun getClaimNames(): Set<String> = claims.keys

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
    }
    return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
}

/** `openbank-account-service` calls as the Keycloak client `openbank-account`. */
fun pactClientOf(consumer: String): String = consumer.removeSuffix("-service")
