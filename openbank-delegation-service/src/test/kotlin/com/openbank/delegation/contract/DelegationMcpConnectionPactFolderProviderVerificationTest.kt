// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.openbank.delegation.integration.McpConnectionActivityIT
import com.openbank.delegation.integration.PaymentProposalApiIT
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Git-pact HTTP provider replay for the customer-edge MCP connection routes (#16650): the
 * connection list (with `clientName` / `lastUsedAtEpochSecond`) and a connection's activity page.
 * Runs on every PR. Partitioned from the other `@PactFolder` classes by provider-state name: this
 * class takes every state naming an "MCP connection".
 *
 * Fixed ids and state names the customer-edge consumer pact must use: [McpConnectionProviderFixture].
 * The broker twin is [DelegationProposalPactBrokerProviderVerificationTest] (the customer-edge
 * broker class), which serves the same states.
 *
 * With no matching interaction committed it verifies nothing and stays green (`@IgnoreNoPactsToVerify`);
 * [McpConnectionPactCoverageTest] then reports a SKIP so the JUnit counts never present that as evidence.
 *
 * The refusals (wrong caller 403, bad limit/cursor 400) are asserted in [McpConnectionActivityIT].
 */
@QuarkusTest
@TestProfile(McpConnectionActivityIT.ConnectProfile::class)
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestSecurity(user = DelegationMcpConnectionPactFolderProviderVerificationTest.EDGE, roles = ["ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"), Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = DelegationMcpConnectionPactFolderProviderVerificationTest.EDGE),
    ],
)
@Provider("openbank-delegation-service")
@PactFolder("../pacts")
@PactFilter(DelegationMcpConnectionPactFolderProviderVerificationTest.STATES)
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
class DelegationMcpConnectionPactFolderProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.target = HttpTestTarget("localhost", testPort.toInt())
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        context?.verifyInteraction()
    }

    @State(McpConnectionProviderFixture.STATE_WITH_ACTIVITY)
    fun connectionWithActivity() = McpConnectionProviderFixture.seed(McpConnectionProviderFixture.PARTY)

    @State(McpConnectionProviderFixture.STATE_NOT_OWNED)
    fun connectionOfAnotherParty() = McpConnectionProviderFixture.seed(McpConnectionProviderFixture.OTHER_PARTY)

    companion object {
        const val EDGE = McpConnectionProviderFixture.EDGE
        const val STATES = McpConnectionProviderFixture.STATES
    }
}
