// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.contract

import io.quarkus.security.runtime.QuarkusSecurityIdentity
import java.util.UUID
import javax.sql.DataSource

/**
 * party-service's merge guard pact (#19284), shared by BOTH account provider replays for the same
 * reason as [CustomerEdgeProtectionReplay]. Replayed as `service-account-openbank-party`: the party
 * read admits that machine by name, and the class-level `pact-verifier` identity would answer 403.
 */
object PartyMergeProtectionReplay {
    const val STATE = "a party with a protected-account request in progress exists"

    // Must match party-service's PartyProtectionPactConsumerTest.
    // Distinct from customer-edge's unknown-party fixture (dddddddddddd). Folder replay shares one database.
    private val PARTY_ID: UUID = UUID.fromString("77777777-8888-4999-8aaa-ffffffffffff")
    private val REQUEST_ID: UUID = UUID.fromString("77777777-8888-4999-8aaa-eeeeeeeeeeee")

    fun appliesTo(description: String): Boolean =
        description.startsWith("GET merge-guard protection") && !description.contains("no M2M identity")

    fun identity(): QuarkusSecurityIdentity = CustomerEdgeProtectionReplay.serviceIdentity("openbank-party")

    /** Idempotent: a request that owns no account, the case the open-account guard cannot see. */
    fun seed(dataSource: DataSource) {
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                INSERT INTO protected_account_requests (id, party_id, debtor_legal_name,
                    declared_no_other_protected_account, requested_on, due_by, operational_due_by, status, created_at)
                VALUES (?, ?, 'Pact Fixture', true, DATE '2026-11-24', DATE '2026-12-01', DATE '2026-12-01',
                    'AWAITING_COURT_NOTICE', now())
                ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, REQUEST_ID)
                s.setObject(2, PARTY_ID)
                s.executeUpdate()
            }
        }
    }
}
