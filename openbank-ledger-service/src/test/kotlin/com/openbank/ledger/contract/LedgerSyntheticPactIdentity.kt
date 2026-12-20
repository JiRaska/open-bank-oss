// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.contract

import au.com.dius.pact.provider.junit5.PactVerificationContext
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.security.TestIdentityAssociation
import org.eclipse.microprofile.jwt.JsonWebToken

const val INTEREST_SYNTHETIC_PACT_STATE = "Ledger trusts the named Interest synthetic posting identity"
const val FACTORING_SYNTHETIC_PACT_STATE = "Ledger trusts the named Factoring synthetic posting identity"
private const val INTEREST_CLIENT = "openbank-interest"
private const val FACTORING_CLIENT = "openbank-factoring"
private const val INTEREST_PRINCIPAL = "service-account-$INTEREST_CLIENT"
private const val FACTORING_PRINCIPAL = "service-account-$FACTORING_CLIENT"

class LedgerSyntheticPactProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "openbank.synthetic.trusted-principals" to "$INTEREST_PRINCIPAL,$FACTORING_PRINCIPAL",
        // The synthetic seller/debtor accounts in FactoringLedgerPostJournalPactConsumerTest.
        "openbank.ledger.factoring-bindings" to
            "CREDIT:77777777-7777-7777-7777-777777777777," +
            "DEBIT:88888888-8888-8888-8888-888888888888",
    )
}

/** Grant only a named consumer's explicit synthetic state its identity; restore the ordinary verifier afterwards. */
fun verifyWithSyntheticIdentity(context: PactVerificationContext?, identities: TestIdentityAssociation) {
    if (context == null) return
    val states = context.interaction.providerStates.map { it.name }
    val client = when {
        context.pact.consumer.name == "openbank-interest-service" && INTEREST_SYNTHETIC_PACT_STATE in states ->
            INTEREST_CLIENT
        context.pact.consumer.name == "openbank-factoring-service" && FACTORING_SYNTHETIC_PACT_STATE in states ->
            FACTORING_CLIENT
        else -> {
            context.verifyInteraction()
            return
        }
    }
    val previous = identities.testIdentity
    val principalName = "service-account-$client"
    val claims = mapOf("azp" to client, "preferred_username" to principalName, "sub" to "$client-pact-fixture")
    val principal = object : JsonWebToken {
        override fun getName(): String = principalName
        override fun getClaimNames(): Set<String> = claims.keys

        @Suppress("UNCHECKED_CAST")
        override fun <T> getClaim(claimName: String): T? = claims[claimName] as? T
    }
    identities.setTestIdentity(QuarkusSecurityIdentity.builder().setPrincipal(principal).addRole("ROLE_API").build())
    try {
        context.verifyInteraction()
    } finally {
        identities.setTestIdentity(previous)
    }
}
