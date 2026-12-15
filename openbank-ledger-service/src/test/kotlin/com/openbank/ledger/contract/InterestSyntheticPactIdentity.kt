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
private const val CONSUMER = "openbank-interest-service"
private const val CLIENT = "openbank-interest"
private const val PRINCIPAL = "service-account-$CLIENT"

class InterestSyntheticPactProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf("openbank.synthetic.trusted-principals" to PRINCIPAL)
}

/** Grant only the Interest pact's explicit state its named identity, and restore the usual verifier after it. */
fun verifyWithInterestSyntheticIdentity(context: PactVerificationContext?, identities: TestIdentityAssociation) {
    if (context == null) return
    if (context.pact.consumer.name != CONSUMER ||
        context.interaction.providerStates.none { it.name == INTEREST_SYNTHETIC_PACT_STATE }
    ) {
        context.verifyInteraction()
        return
    }
    val previous = identities.testIdentity
    val claims = mapOf("azp" to CLIENT, "preferred_username" to PRINCIPAL, "sub" to "interest-pact-fixture")
    val principal = object : JsonWebToken {
        override fun getName(): String = PRINCIPAL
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
