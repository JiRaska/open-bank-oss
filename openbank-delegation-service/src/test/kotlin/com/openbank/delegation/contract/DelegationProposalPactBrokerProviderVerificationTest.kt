// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.core.model.Pact
import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Consumer
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import com.openbank.delegation.integration.PaymentProposalApiIT
import com.openbank.delegation.integration.SwitchableApprovalSca
import com.openbank.delegation.integration.SwitchableMandateDirectory
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith
import java.net.URL
import java.util.UUID

/** Verifies the Customer Edge payment-proposal Pact using the HTTP and PostgreSQL fixture. */
@QuarkusTest
// The MCP connection and ADR-0400 mandate routes answer 404 unless connect is enabled (same
// profile as the @PactFolder twin); proposal routes ignore the switch.
@TestProfile(PaymentProposalApiIT.ConnectProfile::class)
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestSecurity(user = DelegationProposalProviderFixture.EDGE, roles = ["ROLE_OPERATOR", "ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
        Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = DelegationProposalProviderFixture.EDGE),
    ],
)
@Provider("openbank-delegation-service")
@Consumer("openbank-customer-edge")
@PactBroker
@IgnoreNoPactsToVerify(ignoreIoErrors = "false")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
class DelegationProposalPactBrokerProviderVerificationTest : DelegationProposalProviderFixture() {

    @TestHTTPResource
    lateinit var applicationUrl: URL

    @Inject
    lateinit var mandates: SwitchableMandateDirectory

    @Inject
    lateinit var sca: SwitchableApprovalSca

    private lateinit var replayed: Pact

    private val held by lazy { HeldPaymentProviderFixture(mandates, sca) }

    @AfterEach
    fun stopSca() = held.close()

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.let { replayed = it.pact }
        context?.target = HttpTestTarget(applicationUrl.host, applicationUrl.port)
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        if (context == null) return
        // Pact has already seeded the interaction state. The 403 probe must preserve it.
        given()
            .header("X-Customer-Party-Id", UUID.randomUUID())
            .get("/api/v1/payment-proposals/$PROPOSAL?partyId=$PARTY")
            .then()
            .statusCode(403)
        context.verifyInteraction()
    }

    @State("a PENDING payment proposal exists for the customer")
    fun pendingProposal() = seed("PENDING")

    @State("an APPROVED payment proposal exists for the customer")
    fun approvedProposal() = seed("APPROVED")

    // #16650: customer-edge's MCP connection interactions reach this broker twin too (same consumer).
    @State(McpConnectionProviderFixture.STATE_WITH_ACTIVITY)
    fun mcpConnectionWithActivity() = McpConnectionProviderFixture.seed(McpConnectionProviderFixture.PARTY)

    @State(McpConnectionProviderFixture.STATE_NOT_OWNED)
    fun mcpConnectionOfAnotherParty() = McpConnectionProviderFixture.seed(McpConnectionProviderFixture.OTHER_PARTY)

    // ADR-0400 — same states as the @PactFolder twin (pact-twin-state-parity, #9752).
    @State("an MCP grant allowed to make a payment proposal has a spending mandate")
    fun grantWithMandate() = seedMandateGrant(withMandate = true)

    @State("an MCP grant allowed to make a payment proposal exists for the customer")
    fun grantWithoutMandate() = seedMandateGrant(withMandate = false)

    // #15759 — customer-edge's held payment calls; same states as their @PactFolder class.
    @State(HeldPaymentProviderFixture.TWO_SIGNATURES)
    fun heldPaymentTwoSignatures() = held.twoSignatures()

    @State(HeldPaymentProviderFixture.CLAIMED_AND_SIGNED)
    fun heldPaymentClaimedAndSigned() = held.claimedAndSigned(replayed)
}
