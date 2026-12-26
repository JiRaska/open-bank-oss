// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.vop.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.openbank.vop.PostgresTestResource
import com.openbank.vop.VopVerifyTraceContractIT
import com.openbank.vop.e2e.NameLookupHttpServerResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Replays the committed consumer contracts against the running service, on every pull request
 * (ADR-0063). Without it a consumer pact proves nothing about the path or the answer.
 *
 * Shares [VopVerifyTraceContractIT.VopTraceProfile] so that it adds no further Quarkus boot to this
 * module's test JVM. The missing-identity interactions (401) run in
 * [VopNegativeAuthProviderVerificationTest].
 *
 * Any `@State` added here must be added to [VopPactBrokerProviderVerificationTest] too.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(NameLookupHttpServerResource::class)
@TestProfile(VopVerifyTraceContractIT.VopTraceProfile::class)
@TestSecurity(user = "pact-verifier", roles = ["ROLE_OPERATOR"])
@Provider("openbank-vop-service")
@PactFolder("../pacts")
@PactFilter("^(?!" + NEGATIVE_AUTH_STATE + "\$).*\$")
class VopPactProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.target = HttpTestTarget("localhost", testPort.toInt())
        context?.addStateChangeHandlers(this)
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        context?.verifyInteraction()
    }

    /** Served by [NameLookupHttpServerResource]; nothing to seed. */
    @State(HOLDER_STATE)
    fun holderExists() = Unit
}

/** The state name customer-edge uses for the account whose holder [NameLookupHttpServerResource] serves. */
const val HOLDER_STATE = "the bank holds a CZ account of Jiřina Nováčková"

/** The state name consumers use for their missing-identity interaction. */
const val NEGATIVE_AUTH_STATE = "no valid M2M identity is presented"
