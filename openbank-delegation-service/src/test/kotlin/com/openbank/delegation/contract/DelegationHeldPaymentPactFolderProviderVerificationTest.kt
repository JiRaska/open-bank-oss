// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.core.model.Pact
import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.openbank.delegation.integration.BusinessSigningApiIT
import com.openbank.delegation.integration.SwitchableApprovalSca
import com.openbank.delegation.integration.SwitchableMandateDirectory
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Git-pact HTTP replay of the three calls customer-edge makes to hold a company payment (#15759).
 * Runs on every PR and takes every state naming a "held payment". The broker twin is
 * [DelegationProposalPactBrokerProviderVerificationTest]. Refusals: `HeldPaymentInitiatorScaIT`.
 */
@QuarkusTest
@QuarkusTestResource(BusinessSigningApiIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestSecurity(user = HeldPaymentProviderFixture.EDGE, roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
        Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = HeldPaymentProviderFixture.EDGE),
    ],
)
@Provider("openbank-delegation-service")
@PactFolder("../pacts")
@PactFilter(HeldPaymentProviderFixture.STATES)
class DelegationHeldPaymentPactFolderProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @Inject
    lateinit var mandates: SwitchableMandateDirectory

    @Inject
    lateinit var sca: SwitchableApprovalSca

    @Inject
    lateinit var testIdentity: TestIdentityAssociation

    private lateinit var replayed: Pact

    private val held by lazy { HeldPaymentProviderFixture(mandates, sca) }

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.let { replayed = it.pact }
        context?.target = HttpTestTarget("localhost", testPort.toInt())
    }

    @AfterEach
    fun stopSca() = held.close()

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        context?.verifyInteraction()
        assertRefusedWithoutIdentity()
    }

    /** The requests that were just accepted from customer-edge, sent without a token. */
    private fun assertRefusedWithoutIdentity() {
        testIdentity.setTestIdentity(null)
        val claim = HeldPaymentProviderFixture.post(
            "/approval-requests/submissions/claim",
            HeldPaymentProviderFixture.claimRequest(),
        )
        assertThat(claim.statusCode).describedAs("claim without identity").isEqualTo(HTTP_UNAUTHORIZED)
        val hold = HeldPaymentProviderFixture.post("/approval-requests", HeldPaymentProviderFixture.holdRequest())
        assertThat(hold.statusCode).describedAs("hold without identity").isEqualTo(HTTP_UNAUTHORIZED)
    }

    @State(HeldPaymentProviderFixture.TWO_SIGNATURES)
    fun twoSignatures() = held.twoSignatures()

    @State(HeldPaymentProviderFixture.CLAIMED_AND_SIGNED)
    fun claimedAndSigned() = held.claimedAndSigned(replayed)

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
    }
}
