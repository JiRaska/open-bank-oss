// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.contract

import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.sql.Connection
import javax.sql.DataSource

/**
 * States and caller for psd2-service's `ConsentWritePactConsumerTest` (#15016). They replay as psd2's own
 * principal: [com.openbank.consent.infrastructure.security.ThirdPartyConsentScope] confines that caller, so
 * a replay as anybody else would prove a route psd2 may not be allowed to use.
 */
object ThirdPartyConsentPactFixture {
    const val CREATE_STATE = "psd2-service may record a third-party consent"
    const val PENDING_STATE = "a PENDING_SCA third-party consent exists"
    const val ACTIVE_STATE = "an ACTIVE third-party consent exists"
    val STATES = setOf(CREATE_STATE, PENDING_STATE, ACTIVE_STATE)

    /** Must equal the ids in openbank-psd2-service's ConsentWritePactConsumerTest. */
    private const val PENDING_ID = "a5016001-0000-4000-8000-000000000001"
    private const val ACTIVE_ID = "a5016001-0000-4000-8000-000000000002"
    private const val PARTY_ID = "a5016002-0000-4000-8000-000000000001"
    private const val GRANTEE_ID = "PSDCZ-CNB-00000001"
    private const val IBAN = "CZ6508000000192000145399"

    val identity: QuarkusSecurityIdentity
        get() {
            val jwt = mockk<JsonWebToken>(relaxed = true)
            every { jwt.name } returns "service-account-openbank-psd2"
            every { jwt.subject } returns "synthetic-psd2-subject"
            every { jwt.getClaim<String>("azp") } returns "openbank-psd2"
            every { jwt.getClaim<String>("preferred_username") } returns "service-account-openbank-psd2"
            return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
        }

    fun seedPending(dataSource: DataSource) = seed(dataSource, PENDING_ID, "PENDING_SCA")

    fun seedActive(dataSource: DataSource) = seed(dataSource, ACTIVE_ID, "ACTIVE")

    /** pact-jvm runs a state more than once per interaction, so the row is put back rather than added. */
    private fun seed(dataSource: DataSource, id: String, status: String) = dataSource.connection.use { c ->
        c.autoCommit = false
        val reset = c.prepareStatement("UPDATE consents SET status = ? WHERE id = ?::uuid").use { ps ->
            ps.setString(1, status)
            ps.setString(2, id)
            ps.executeUpdate()
        }
        if (reset == 0) insert(c, id, status)
        c.commit()
    }

    private fun insert(c: Connection, id: String, status: String) {
        c.prepareStatement(INSERT_CONSENT).use { ps ->
            ps.setString(1, id)
            ps.setString(2, PARTY_ID)
            ps.setString(3, GRANTEE_ID)
            ps.setString(4, status)
            ps.executeUpdate()
        }
        child(c, "INSERT INTO consent_scopes (consent_id, scope) VALUES (?::uuid, ?)", id, "ACCOUNTS_READ")
        child(c, "INSERT INTO consent_accounts (consent_id, iban) VALUES (?::uuid, ?)", id, IBAN)
    }

    private fun child(c: Connection, sql: String, id: String, value: String) {
        c.prepareStatement(sql).use { ps ->
            ps.setString(1, id)
            ps.setString(2, value)
            ps.executeUpdate()
        }
    }

    private val INSERT_CONSENT = """
        INSERT INTO consents (
            id, party_id, grantee_id, grantee_type, grantee_name, status,
            valid_from, valid_to, frequency_per_day, created_at, updated_at
        ) VALUES (
            ?::uuid, ?::uuid, ?, 'TPP', 'Synthetic Pay', ?,
            NOW() - INTERVAL '1 day', NOW() + INTERVAL '30 days', 4, NOW(), NOW()
        )
    """.trimIndent()
}
