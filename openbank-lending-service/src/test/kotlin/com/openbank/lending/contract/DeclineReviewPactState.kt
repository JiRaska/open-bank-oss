// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.contract

import io.quarkus.redis.datasource.RedisDataSource
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.junit.QuarkusTestProfile
import org.eclipse.microprofile.config.ConfigProvider
import org.eclipse.microprofile.jwt.JsonWebToken
import java.sql.DriverManager

/**
 * Provider state, caller and configuration for customer-edge's decline-review pact. Shared by the
 * folder and the broker replay so the two cannot drift.
 *
 * The customer route admits one named caller: the edge's own service account, proven by the verified
 * token claims. The other interactions of this provider replay as the shared `ROLE_API` client, which
 * that route refuses, so an interaction in this state replays as [edgeIdentity].
 */
object DeclineReviewPactState {
    const val NAME = "an engine-declined application of the pact customer has no review yet"

    private const val APP = "0190a4c0-0000-7000-8000-0000000a0002"
    private const val PARTY = "0190a4c0-0000-7000-8000-0000000c0002"
    private const val EDGE_CLIENT = "openbank-edge"
    private const val EDGE_PRINCIPAL = "service-account-$EDGE_CLIENT"

    /** Customer intake is off by default and refuses every caller until its principal is named. */
    class IntakeEnabled : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "lending.intake.enabled" to "true",
            "lending.intake.caller-principal" to EDGE_PRINCIPAL,
        )
    }

    fun edgeIdentity(): QuarkusSecurityIdentity {
        val jwt = object : JsonWebToken {
            private val claims = mapOf(
                "azp" to EDGE_CLIENT,
                "preferred_username" to EDGE_PRINCIPAL,
                "sub" to "pact-customer-edge-subject",
            )

            override fun getName(): String = EDGE_PRINCIPAL

            override fun getClaimNames(): Set<String> = claims.keys

            @Suppress("UNCHECKED_CAST") // JsonWebToken declares getClaim with a caller-chosen type
            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_OPERATOR").build()
    }

    /**
     * An application only the engine declined, inside the review window, with no review. A stored
     * replay record would answer 201 without reaching the service, so it is removed as well.
     */
    fun seed(redis: RedisDataSource) {
        val replays = redis.key().keys("*lending:intake-decline-review:*")
        if (replays.isNotEmpty()) redis.key().del(*replays.toTypedArray())
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c ->
            c.createStatement().use { s ->
                s.addBatch("DELETE FROM loan_decline_review WHERE application_id = '$APP'")
                s.addBatch(
                    "INSERT INTO loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
                        "term_periods, first_due_date, status, proposed_by, decision_outcome, decision_reasons, " +
                        "policy_versions, decided_engine_at) VALUES ('$APP', '$PARTY', 120000.00, 'CZK', 0.080000, " +
                        "12, CURRENT_DATE + 30, 'DECLINED', 'pact-seed', 'DECLINE', 'AFFORDABILITY', 'pact-policy', " +
                        "NOW()) ON CONFLICT (id) DO UPDATE SET decided_engine_at = NOW()",
                )
                s.executeBatch()
            }
        }
    }
}
