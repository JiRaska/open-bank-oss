// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.contract

import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.math.BigInteger
import java.util.UUID
import javax.sql.DataSource

/**
 * customer-edge's protected-account status pact, shared by BOTH account provider replays (the
 * `@PactFolder` PR lane and the `@PactBroker` main lane) so they cannot drift — the lesson of
 * [TaxReportingReplayIdentity].
 *
 * The interaction is replayed as the verified `service-account-openbank-edge` identity: the party
 * read admits that one machine (rego `account.protected.partyStatus`), and the class-level
 * `pact-verifier` identity is no staff member, so it would answer 403.
 */
object CustomerEdgeProtectionReplay {
    const val STATE = "a party with an ESTABLISHED protected account exists"
    const val UNKNOWN_PARTY_STATE = "no account and no protected-account request exist for the party"

    // Must match customer-edge's consumer test.
    val PARTY_ID: UUID = UUID.fromString("77777777-8888-4999-8aaa-aaaaaaaaaaaa")
    val ACCOUNT_ID: UUID = UUID.fromString("77777777-8888-4999-8aaa-bbbbbbbbbbbb")
    private val REQUEST_ID: UUID = UUID.fromString("77777777-8888-4999-8aaa-cccccccccccc")

    fun appliesTo(description: String): Boolean = description.contains("protected-account status of a party")

    fun identity(): QuarkusSecurityIdentity = serviceIdentity("openbank-edge")

    /** The verified client_credentials identity of [client], holding ROLE_API only. */
    internal fun serviceIdentity(client: String): QuarkusSecurityIdentity {
        val name = "service-account-$client"
        val jwt = object : JsonWebToken {
            private val claims: Map<String, Any> = mapOf(
                "azp" to client,
                "preferred_username" to name,
                "sub" to "$client-sa-subject",
            )

            override fun getName(): String = name

            override fun getClaimNames(): Set<String> = claims.keys

            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
    }

    /** Idempotent: the account and an ESTABLISHED request designating it (all V39 CHECKs hold). */
    fun seed(dataSource: DataSource) {
        val bban = "7788" + "0".repeat(15) + "1"
        val checksum = 98 - BigInteger("${bban}123500").mod(BigInteger.valueOf(97)).toInt()
        execute(
            dataSource,
            """
            INSERT INTO accounts (id, account_number, account_type, party_id, product_id, currency_code, status,
                                  opened_at, terms_version)
            VALUES (?, ?, 'CURRENT', ?, ?, 'CZK', 'ACTIVE', now(), 'pact-fixture')
            ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            ACCOUNT_ID,
            "CZ${checksum.toString().padStart(2, '0')}$bban",
            PARTY_ID,
            UUID.randomUUID(),
        )
        execute(
            dataSource,
            """
            INSERT INTO protected_account_requests (id, party_id, debtor_legal_name, declared_no_other_protected_account,
                requested_on, due_by, operational_due_by, status, court_notice_reference, court_notice_received_on,
                court_notice_payer_account, court_notice_enforced_account, court_notice_recorded_by,
                court_notice_source_message_id, court_notice_verification, proposed_by, approved_by,
                opened_account_id, account_id, established_on, created_at)
            VALUES (?, ?, 'Pact Fixture', true, DATE '2026-11-24', DATE '2026-12-01', DATE '2026-12-01', 'ESTABLISHED',
                'ref', DATE '2026-11-25', '123/0100', '456/0300', 'pact-intake', ?, 'VERIFIED', 'pact-officer',
                'pact-approver', ?, ?, DATE '2026-12-01', now())
            ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            REQUEST_ID,
            PARTY_ID,
            "pact-dm-$REQUEST_ID",
            ACCOUNT_ID,
            ACCOUNT_ID,
        )
    }

    private fun execute(dataSource: DataSource, sql: String, vararg args: Any) {
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { s ->
                args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
                s.executeUpdate()
            }
        }
    }
}
